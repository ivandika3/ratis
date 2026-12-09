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

This note describes the RATIS-2847 restructuring in the working tree as reviewed on 2026-12-09. It complements [the implementation comparison](raft-append-ordering-comparison.md) and [performance workload instructions](append-performance.md). It records implementation contracts and remaining limitations; it does not claim measured performance parity with the previous implementation, Ozone, etcd, or Sofa-JRaft.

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

The overload accepting `beforeAppend` obtains submission capacity first, then invokes the configuration update before new entries' state-machine callbacks. The concrete log implementation still resolves conflicts and protects the committed prefix before inserting new entries. The callback is not a rollback transaction: if a runtime failure occurs after a prefix of an operation has changed configuration or memory state, the handler closes the division rather than continuing with partially accepted state. See [the interface contract][contract], [segmented acceptance][segmented], [configuration hook and failure handling][acceptance].

The default interface implementation preserves compatibility by delegating to the existing append implementation and may block. `RaftLogBase` serializes its callback overload using the existing sequential runner. The segmented log overrides both overloads to provide capacity-aware acceptance; the memory log performs its acceptance synchronously. Callers must not assume that every third-party `RaftLog` adapter automatically has the segmented implementation's nonblocking submission behavior. See [defaults][contract], [base implementation][base], and [memory implementation][memory].

## Bounded disk queue and ordered staging

The physical `DataBlockingQueue` retains its configured byte and element limits. The new worker submission path does not increase those limits or wait for physical queue space on the follower's accepting thread. Instead:

1. `startAppend()` reserves the ordinary append-submission slot or returns its current availability notification.
2. During the accepted operation, tasks are offered inline when there is no staged predecessor. This retains overlap between I/O and processing of later entries in the batch.
3. If a task cannot fit, it and the remaining tasks of that accepted batch are staged in order.
4. `endAppend()` offers the staged tasks without waiting. If needed, the single append executor waits for the disk worker to free queue capacity and finishes publishing the batch.
5. The availability notification completes when submission finishes, not when disk persistence finishes. Another append may then be accepted while disk writes remain in progress.

At most one ordinary accepted append is waiting to finish submission. This bounds ordinary staging by one accepted request's task batch, in addition to the bounded disk queue; it is not a fixed additional byte limit independent of request size. Snapshot control batches can follow that batch in a separate ordered chain, so the total staging bound must not be described simply as “queue plus one batch” for arbitrarily many snapshot operations. See [submission state and admission][worker-state], [publication][worker-submit], and [task creation][worker-add].

This is a bound on physical submission and ordinary staging, not on total outstanding durability work. With asynchronous flush enabled, the worker can drain physical tasks into flush-executor work and pending durability futures faster than storage completes them. Those pending operations can grow separately from the physical queue. A global memory/byte bound would require additional end-to-end durability backpressure; this restructuring does not provide that bound.

The submission monitor protects ordering state, task lists, and notification. Waiting for disk capacity happens in the append executor, with that monitor released. The server monitor and log lock are not held by that executor while it waits. Tasks already published remain in the physical queue's order; a later accepted conflicting append cannot jump ahead of a staged predecessor.

## Durability belongs to the actual pending operation

The segmented log records a separate caller-facing future for each pending term/index. A duplicate or overlapping request gets the pending futures for its matching prefix plus futures for any newly accepted suffix. Seeing matching memory entries therefore does not cause premature success while the original write or state-machine data flush is incomplete. See [pending future registration][pending] and [matching-prefix futures][segmented].

Truncation removes mappings for the replaced suffix so the replacement owns its own durability. Successful cleanup uses `remove(termIndex, future)`, ensuring an old completion cannot remove a newer operation stored at the same key. The handler also checks the request term and final term/index after its futures complete. These layers address different questions: which operation became durable, and whether the RPC may still acknowledge that state now. A completed future from an unrelated operation is never substituted solely because a starting index is occupied. See [truncation][truncate], [pending registration][pending], and [final acknowledgement][completion].

Both segmented and memory logs check for attempts to replace committed entries before destructive conflict resolution, and reject truncation at or below the committed index. These log-owned invariants reduce reliance on handler-only protection. They supplement protocol serialization; they do not replace current-term, lifecycle, or snapshot checks. See [segmented checks][segmented], [segmented truncation][truncate], and [memory checks][memory].

On close, the log fails caller-facing pending futures without completing the worker's task futures on their behalf. The worker fails unsubmitted and queued tasks and wakes submission waiters. No new acceptance should be inferred from a close notification. See [log close][close] and [worker failure handling][worker-fail].

## A flush index must describe the current logical suffix

Logical truncation can replace memory entries before the disk worker reaches the truncate task. During that interval, its old high flush index describes the removed suffix. Exposing that index unchanged would let a heartbeat advance commit over a replacement entry that has not become durable.

`flushIndexLimit` invalidates that suffix immediately when truncation is accepted. `getFlushIndex()` caps the worker's physical progress by the active logical limit, while respecting the installed snapshot index. The truncate task is fenced behind earlier asynchronous flush callbacks, resets the worker's completion index for the new suffix, and only successful completion can clear the corresponding limit. An older truncate completion cannot clear a newer truncate's limit because clearing uses compare-and-set on that operation's reference. See [logical truncation][truncate], [flush-index reads][flush-index], and [worker truncate completion][worker-truncate].

Each limit installation and successful clearing publishes a fresh reference. A reader captures the reference, reads the worker index, and retries if the reference changed. A complete install-and-clear cycle therefore cannot masquerade as an unchanged limit while the reader combines an old worker index with the replacement log. This is an identity check across generations, not merely a comparison of numeric index values.

Asynchronous flushes may execute with overlap, but their callbacks are chained in submission order so only a complete durable prefix advances the flush index and completes entry futures. A later callback cannot make an earlier unfinished state-machine flush disappear from that prefix. `WriteLogTasks` starts at the actual recovered index, including the empty-log value, so the first entry is not considered complete through an implicit initial zero. Truncation resets its completion index before replacement entries execute, so a replacement cannot borrow durability from an older entry at the same index. See [callback ordering][flush], [completion-index initialization][worker-start], and [worker truncate completion][worker-truncate].

`pendingFlushNum` is owned exclusively by the disk worker and counts writes since its last scheduled flush. Scheduling, truncation, and snapshot controls reset it on that thread; asynchronous callbacks only publish durable progress and complete futures. This avoids a callback racing with the worker's scheduling counter. Unsafe-flush mode retains its explicitly weaker configured durability semantics; the ordered safe asynchronous path does not turn unsafe mode into durable acknowledgement. See [flush scheduling][flush-scheduling].

## Snapshots must preserve accepted writes

Snapshot synchronization no longer clears the physical disk queue. It is an ordered control task following earlier accepted operations, including any batch still being published. The snapshot task waits for earlier asynchronous flush futures before advancing worker indexes. This preserves a retained suffix whose persistence was already accepted but not completed.

`onSnapshotInstalled()` groups snapshot synchronization, applicable segment closure, and purge behind the submission chain. Its returned future combines synchronization and purge completion. `getFlushIndex()` also respects the installed snapshot index. Asynchronous flush operations are tracked so an earlier flush cannot be silently discarded from the snapshot completion contract. See [snapshot installation][snapshot], [snapshot control task][worker-snapshot], and [flush tracking][flush].

## Monitor scope and compatibility limitations

The server monitor protects mutation-time term/lifecycle/prefix validation, log acceptance, configuration visibility, and the final commit/reply decision. The explicit role-transition, capacity, and durability future waits occur outside it. Admission still uses the same monitor as term changes; retries never rely on the earlier admission result alone.

The acceptance operation is not universally constant-time or nonblocking. It acquires the log lock, processes the entry batch and conflicts, runs state-machine callbacks, and updates the cache. In particular, the existing contract requires writing state-machine data before cache insertion. Slow user callbacks can still delay other operations needing the server monitor. Metadata persistence remains synchronous under the server monitor as before. See [the acceptance call][acceptance], [state-machine data before cache insertion][pending], and [metadata persistence][metadata].

Legacy synchronous append/control producers retain their blocking interface. Their disk-task submission waits behind staged accepted work so they cannot overtake it, then uses the existing timed queue-offer loop. A legacy producer stalled while holding the log lock can indirectly delay a later follower acceptance acquiring that lock. Migrating every legacy producer and making all callbacks nonblocking would be additional work; this patch specifically removes follower-path physical queue-capacity waits. See [legacy submission][worker-add].

The compose configuration flag is retained. Enabled composition sequences logical acceptance of same-term non-heartbeat requests; it no longer sequences full disk persistence. Higher-term requests do not wait on an obsolete term's acceptance chain. Heartbeats bypass that chain but still undergo current-state checks. Rejection or transient lifecycle failure completes the acceptance notification normally, so it does not poison subsequent requests. Disabled composition goes directly to the same capacity-aware acceptance interface. Both modes preserve mutation-time and acknowledgement-time validation. See [same-term composition][handler].

## Scope of further simplification

The large handler-side pending-index implementation has been deleted. Remaining state corresponds to three independent facts: protocol admission/acceptance order, accepted disk submission order, and durability of the actual entry operation. Combining their futures would recreate either premature acknowledgement or unnecessary disk serialization.

The smallest useful follow-up would be to encapsulate the worker's append/snapshot submission state behind the existing worker methods if its maintenance grows harder. The interface should keep reservation, acceptance, publication order, and close failure explicit. Moving that state back into the RPC handler, adding another generic queue facade, or replacing it with an unbounded executor would not remove the underlying ordering requirements. No further architectural cleanup is claimed necessary for this change without concrete evidence from review or measurement.

## Validation

The selected correctness checks passed 65 distinct test cases across the selected runs: 23 append regressions, 33 segmented-log cases, two memory-log cases, three gRPC snapshot cases, one gRPC stale-append case, one data-stream cluster case, and two asynchronous/streaming FileStore cases. The four state-machine-data parameter cases were rerun successfully after strengthening their final-index assertion. Checkstyle and SpotBugs passed across the selected reactor and its dependencies.

The new deterministic regressions reproduced duplicate durability, committed overwrite, overlapping suffix, and asynchronous flush failures before their fixes. They also cover capacity waits during term changes, close, retained snapshot suffixes, configuration/callback ordering, first-entry durability, out-of-order flush completion, heartbeat commit during pending truncation, whole-log truncation, and no-op truncation. Both composition settings are covered for the protocol races. The existing state-machine data test now requires the final accepted entry to become durable in every mode: the ordered callback chain prevents a later callback from regressing the flush index when multiple flushes share one state-machine future.

All ten benchmark scenarios passed write acknowledgement and readback verification. The [local benchmark results](append-performance-results.md) retain the full measurements, warmups, source identity, and comparison limits. They do not establish representative deployment or Ozone parity; the compose flag remains in place.

[contract]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server-api/src/main/java/org/apache/ratis/server/raftlog/RaftLog.java:51
[handler]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/impl/AppendEntriesHandler.java:116
[acceptance]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/impl/AppendEntriesHandler.java:164
[completion]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/impl/AppendEntriesHandler.java:221
[base]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/RaftLogBase.java:347
[memory]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/memory/MemoryRaftLog.java:191
[segmented]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLog.java:488
[pending]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLog.java:449
[truncate]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLog.java:377
[snapshot]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLog.java:579
[close]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLog.java:602
[worker-state]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java:161
[worker-submit]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java:339
[worker-add]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java:464
[worker-fail]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java:441
[worker-snapshot]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java:295
[flush]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java:620
[metadata]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/impl/RaftServerImpl.java:676

[flush-index]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLog.java:558

[worker-truncate]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java:946

[worker-start]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java:263

[flush-scheduling]: /Users/ivan.andika/.codex/worktrees/c7b8/ratis-community/ratis-server/src/main/java/org/apache/ratis/server/raftlog/segmented/SegmentedRaftLogWorker.java:584
