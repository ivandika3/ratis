<!--
  Licensed to the Apache Software Foundation (ASF) under one
  or more contributor license agreements.  See the NOTICE file
  distributed with this work for additional information
  regarding copyright ownership.  The ASF licenses this file
  to you under the Apache License, Version 2.0 (the
  "License"); you may not use this file except in compliance
  with the License.  You may obtain a copy of the License at

      http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
-->

# Append acceptance and durability

RATIS-2847 protects followers from delayed requests that passed admission before a term change. The server serializes protocol decisions, the log owns accepted entries, and the disk worker establishes durability. See the [workload instructions](append-performance.md) and [historical measurements](append-performance-results.md).

## One authoritative accepted log

The handler no longer maintains `NavigableIndices`, a second view of pending term/index ranges whose shared future could be mistaken for proof that a different request's entries existed. The log implementation now owns synchronous acceptance and the durability futures for matching pending entries. Protocol synchronization still belongs to the server monitor. This is a focused change to those responsibilities, not conversion to an etcd-style single-owner protocol event loop.

The lifecycle of a normal append is:

```text
RPC admission and role transition
  -> wait outside monitor for role shutdown / preceding same-term acceptance
  -> under server monitor: validate current state and try log acceptance
       retry: no log effect; wait outside monitor for advisory capacity notification
       accepted: publish authoritative memory state and establish persistence order
  -> wait outside monitor for this request's durability futures
  -> under server monitor: revalidate, advance commit, construct reply
```

See [handler orchestration][handler] and [acceptance and retry][acceptance]. Metadata persistence in `changeToFollowerAndPersistMetadata()` remains synchronous; the role-transition future is not an asynchronous metadata-write contract.

## Acceptance and durability are separate results

`RaftLog.tryAppend()` returns one of two results:

- **Accepted:** entries are visible to subsequent log lookups before return, persistence order is established, and returned futures cover durability. A matching entry whose write is pending contributes its existing durability future.
- **Retry:** the attempt has not changed the log or run the configuration callback. The result supplies an advisory capacity future. Completion grants no reservation; the handler must acquire the server monitor, revalidate term/lifecycle/prefix/snapshot state, and try again.

The [segmented log][segmented] and [memory log][memory] resolve conflicts under the write lock. They pass only the changed suffix to the configuration callback before the new entries' state-machine callbacks. For example, if an uncommitted configuration at index 6 follows data at index 5, retrying just entry 5 must leave configuration 6 in effect. A conflicting entry at index 6 must remove it. If a callback fails partway through acceptance, the [handler][acceptance] closes the division because memory state may already have changed.

The [default implementation][contract] can block while submitting to an existing log adapter. [RaftLogBase][base] uses the sequential runner to guard against overlapping mutations. The segmented log additionally provides nonblocking capacity checks.

## Bounded disk queue and ordered staging

The physical disk queue retains its byte and element limits. All producers hold the log write lock. [startAppend()][worker-submit] checks whether earlier staged tasks are still waiting for space. If so, it returns a capacity future before any mutation. Otherwise the worker offers tasks directly to the queue while the accepting thread processes the batch.

When a task cannot fit, [PendingTasks][worker-state] stages it and subsequent tasks in FIFO order. After each dequeue the disk worker [refills the queue][worker-drain] before executing the dequeued task. This also lets the worker see the next write when deciding whether to batch a flush. The worker completes the availability future outside the pending task monitor as soon as all staged tasks have entered the queue. The next request can then be accepted while disk writes remain in flight.

Only one ordinary append can have staged tasks at a time. Additional snapshot controls can follow it in the same FIFO. The amount of staged data depends on request size, and the physical queue limits do not bound the number of pending snapshot controls or the asynchronous flush backlog. [Legacy producers][worker-add] wait for staged tasks before submitting directly to the queue.

## Durability belongs to the actual pending operation

The segmented log records a separate caller-facing future for each pending term/index. A duplicate or overlapping request gets the pending futures for its matching prefix plus futures for any newly accepted suffix. Seeing matching memory entries therefore does not cause premature success while the original write or state-machine data flush is incomplete. See [pending future registration][pending] and [matching-prefix futures][segmented].

Truncation removes mappings for the replaced suffix so the replacement owns its own durability. Successful cleanup uses `remove(termIndex, future)`, ensuring an old completion cannot remove a newer operation stored at the same key. The handler also checks the request term and final term/index after its futures complete. These layers address different questions: which operation became durable, and whether the RPC may still acknowledge that state now. A completed future from an unrelated operation is never substituted solely because a starting index is occupied. See [truncation][truncate], [pending registration][pending], and [final acknowledgement][completion].

Both segmented and memory logs check for attempts to replace committed entries before destructive conflict resolution, and reject truncation at or below the committed index. These log-owned invariants reduce reliance on handler-only protection. They supplement protocol serialization; they do not replace current-term, lifecycle, or snapshot checks. See [segmented checks][segmented], [segmented truncation][truncate], and [memory checks][memory].

On close, the log fails caller-facing pending futures without completing the worker's task futures on their behalf. The worker fails unsubmitted and queued tasks and wakes submission waiters. No new acceptance should be inferred from a close notification. See [log close][close] and [worker failure handling][worker-fail].

## A flush index must describe the current logical suffix

Logical truncation can replace memory entries before the disk worker reaches the truncate task. During that interval, its old high flush index describes the removed suffix. Exposing that index unchanged would let a heartbeat advance commit over a replacement entry that has not become durable.

`flushIndexLimit` invalidates that suffix immediately when truncation is accepted. `getFlushIndex()` caps the worker's physical progress by the active logical limit, while respecting the installed snapshot index. The truncate task is fenced behind earlier asynchronous flush callbacks, resets the worker's completion index for the new suffix, and only successful completion can clear the corresponding limit. An older truncate completion cannot clear a newer truncate's limit because clearing uses compare-and-set on that operation's reference. See [logical truncation][truncate], [flush-index reads][flush-index], and [worker truncate completion][worker-truncate].

A partial truncation normally ends below the last written index. A file operation failure at that lower index must fail the truncate future and leave the limit in place. [The worker][worker-failure] schedules division shutdown once, including when one failed asynchronous flush propagates through many later callbacks.

Each limit installation and successful clearing publishes a fresh reference. A reader captures the reference, reads the worker index, and retries if the reference changed. A complete install-and-clear cycle therefore cannot masquerade as an unchanged limit while the reader combines an old worker index with the replacement log. This is an identity check across generations, not merely a comparison of numeric index values.

Asynchronous flushes may execute with overlap, but their callbacks are chained in submission order so only a complete durable prefix advances the flush index and completes entry futures. A later callback cannot make an earlier unfinished state-machine flush disappear from that prefix. `WriteLogTasks` starts at the actual recovered index, including the empty-log value, so the first entry is not considered complete through an implicit initial zero. Truncation resets its completion index before replacement entries execute, so a replacement cannot borrow durability from an older entry at the same index. See [callback ordering][flush], [completion-index initialization][worker-start], and [worker truncate completion][worker-truncate].

`pendingFlushNum` is owned exclusively by the disk worker and counts writes since its last scheduled flush. Scheduling, truncation, and snapshot controls reset it on that thread; asynchronous callbacks only publish durable progress and complete futures. This avoids a callback racing with the worker's scheduling counter. Unsafe-flush mode retains its explicitly weaker configured durability semantics; the ordered safe asynchronous path does not turn unsafe mode into durable acknowledgement. See [flush scheduling][flush-scheduling].

## Snapshots must preserve accepted writes

Snapshot synchronization no longer clears the physical disk queue. It is an ordered control task following earlier accepted operations, including any batch still being published. The snapshot task waits for earlier asynchronous flush futures before advancing worker indexes. This preserves a retained suffix whose persistence was already accepted but not completed.

`onSnapshotInstalled()` groups snapshot synchronization, applicable segment closure, and purge in submission order. Its returned future combines synchronization and purge completion. `getFlushIndex()` also respects the installed snapshot index. Asynchronous flush operations are tracked so an earlier flush cannot be silently discarded from the snapshot completion contract. See [snapshot installation][snapshot], [snapshot control task][worker-snapshot], and [flush tracking][flush].

## Monitor scope and compatibility limitations

The server monitor protects mutation-time term/lifecycle/prefix validation, log acceptance, configuration visibility, and the final commit/reply decision. The explicit role-transition, capacity, and durability future waits occur outside it. Admission still uses the same monitor as term changes; retries never rely on the earlier admission result alone.

The acceptance operation is not universally constant-time or nonblocking. It acquires the log lock, processes the entry batch and conflicts, runs state-machine callbacks, and updates the cache. In particular, the existing contract requires writing state-machine data before cache insertion. Slow user callbacks can still delay other operations needing the server monitor. Metadata persistence remains synchronous under the server monitor as before. See [the acceptance call][acceptance], [state-machine data before cache insertion][pending], and [metadata persistence][metadata].

Legacy synchronous append/control producers retain their blocking interface. Their disk-task submission waits behind staged accepted work so they cannot overtake it, then uses the existing timed queue-offer loop. A legacy producer stalled while holding the log lock can indirectly delay a later follower acceptance acquiring that lock. Migrating every legacy producer and making all callbacks nonblocking would be additional work; this patch specifically removes follower-path physical queue-capacity waits. See [legacy submission][worker-add].

The compose configuration flag is retained. Enabled composition sequences logical acceptance of same-term non-heartbeat requests; it no longer sequences full disk persistence. Higher-term requests do not wait on an obsolete term's acceptance chain. Heartbeats bypass that chain but still undergo current-state checks. Rejection or transient lifecycle failure completes the acceptance notification normally, so it does not poison subsequent requests. Disabled composition goes directly to the same capacity-aware acceptance interface. Both modes preserve mutation-time and acknowledgement-time validation. See [same-term composition][handler].

## Validation

The [append regressions][tests] cover stale terms, retries under queue saturation, retained snapshots, configuration changes, duplicate durability and heartbeat commits. The [failed truncation test][truncate-test] checks both a missing segment and an invalid file path while replacing entries. The [async flush test][async-test] checks that one failed flush with queued successors triggers a single shutdown.

The [benchmark results](append-performance-results.md) predate the queue refill simplification. They cover a single-host FileStore workload. Representative Ozone measurements and overload tests are still needed to evaluate the compose flag.

[contract]: ../ratis-server-api/src/main/java/org/apache/ratis/server/raftlog/RaftLog.java#L51
[handler]: ../ratis-server/src/main/java/org/apache/ratis/server/impl/AppendEntriesHandler.java#L116
[acceptance]: ../ratis-server/src/main/java/org/apache/ratis/server/impl/AppendEntriesHandler.java#L164
[completion]: ../ratis-server/src/main/java/org/apache/ratis/server/impl/AppendEntriesHandler.java#L221
[base]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/RaftLogBase.java#L360
[memory]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/memory/MemoryRaftLog.java#L191
[segmented]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLog.java#L488
[pending]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLog.java#L449
[truncate]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLog.java#L377
[snapshot]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLog.java#L569
[close]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLog.java#L592
[worker-state]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java#L310
[worker-submit]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java#L393
[worker-add]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java#L406
[worker-fail]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java#L359
[worker-snapshot]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java#L286
[flush]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java#L553
[metadata]: ../ratis-server/src/main/java/org/apache/ratis/server/impl/RaftServerImpl.java#L676
[flush-index]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLog.java#L548
[worker-truncate]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java#L884
[worker-start]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java#L255
[flush-scheduling]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java#L516
[worker-drain]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java#L334
[worker-failure]: ../ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java#L466
[tests]: ../ratis-server/src/test/java/org/apache/ratis/server/impl/TestStaleAppendEntriesReply.java
[truncate-test]: ../ratis-server/src/test/java/org/apache/ratis/server/raftlog/segmented/TestTruncateFailure.java
[async-test]: ../ratis-server/src/test/java/org/apache/ratis/server/raftlog/segmented/TestAsyncFlushFailure.java
