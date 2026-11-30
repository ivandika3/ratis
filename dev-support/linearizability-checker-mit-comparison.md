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

# Ratis and MIT 6.5840 Porcupine integration comparison

Inspected 30 November 2026. Ratis revision: `04d80687857c6c3b9f9fe097a31df58850f70b70`. Local MIT checkout: `/Users/ivan.andika/Documents/Storage/6.5840`, revision `513cac0aef010750fc74688da8a395974a83cf7a`, with origin `git://g.csail.mit.edu/6.5840-golabs-2026`. This is a source comparison of that checkout, not a claim about every course release or the latest upstream source. The inspected harness/model/client files match its `origin/master`; the working tree has only an unrelated untracked `.idea/` directory. The KV and sharded-KV clients still contain assignment stubs, so no passing MIT end-to-end execution is claimed. [M1], [M2]

## Assessment

Both integrations use Porcupine to find a legal sequential order respecting observed invocation/completion intervals. Ratis has stricter verdict handling, a reusable saved-history format, explicit pending/uncertain-operation treatment, and tests for its read-index/lease configurations. MIT has a richer versioned KV workload, per-key decomposition, larger client configurations, simulated request/reply loss, and repeated partition/recovery scenarios. The largest useful additions for Ratis are a noncommutative register/CAS workload and longer campaigns that repeatedly change faults while traffic continues. There is no reason from this comparison to replace the checker engine. [M3], [M4], [M5], [M6], [R1], [R2], [R3], [R4]

| Area | Current Ratis | Local MIT 6.5840 |
| --- | --- | --- |
| Engine and embedding | Porcupine v1.3.1 in a separate Go command, invoked once per saved Java history. | Porcupine v1.0.3 called directly from Go tests. [R5], [R6], [M7], [M3] |
| Application contract | One counter: increment returns the new count; query returns the current count. | Independent keys with values and versions; conditional Put succeeds only at the requested version. [R1], [M4] |
| History boundary | Invocation is saved before calling the public async API; completion is saved before the wrapper future is exposed to the worker. Pending calls remain in the history. | Public Clerk Get/Put is timed synchronously; the complete operation is appended after it returns. Calls that have not returned are absent from the operation slice. [R3], [M3] |
| Ordering clock | Globally increasing event indices allocated under one parent recorder lock. | Timestamp intervals from `time.Since(t0)` in the tester process. The local initialization has a monotonic-clock caveat described below. [R3], [M3] |
| Uncertain operations | Errors/cancellation are recorded as unknown. Unknown increments may have no effect or one effect, and their normalized interval extends through the observation boundary. | `ErrMaybe` is modeled as the result of a version-fenced conditional Put; its interval still ends when the Clerk returns. [R1], [R3], [M4], [M1] |
| Checker timeout | Default 10 seconds. Unknown is inconclusive and fails the workload's required VALID assertion. | Default 1 second. Unknown prints "assuming history is ok" and does not fail the test. [R2], [R6], [R7], [M3] |
| Workload size | Three workers, default 30 operations each, plus setup/fault/recovery reads and writes. | Time-based traffic; KV tests include 15 clients/7 servers/100 keys, snapshot tests include 20 clients/5 servers, and sharded tests run concurrent traffic for 20 or 60 seconds. These are configured sizes, not measured throughput comparisons. [R4], [M5], [M6] |
| Faults and recovery | 48 mini-cluster configurations cover eight scenarios, three read-index types, and both lease settings. Four process configurations cover crash/pause and both lease settings. | Repeated randomized two-way partitions, reliable/unreliable network variants, restart and snapshot scenarios, and sharded group join/leave/controller recovery. [R4], [R7], [M5], [M6], [M8] |
| Execution environment | gRPC mini-clusters and child JVMs with storage directories; process crashes forcibly terminate the child. | This 2026 harness also launches child server processes, while routing RPCs through simulated `labrpc`. Shutdown checkpoints a Persister before killing the process. [R8], [M9], [M10], [M11] |
| Reports | Original and normalized JSON, structured verdict/statistics, HTML, subprocess logs, and retained server logs/storage for process cases. | In-memory operation log and HTML on invalid histories; optional HTML for other results. Annotations include faults and test phases. [R2], [R6], [R8], [M3], [M8] |
| CI selection | Dedicated robustness job currently skips pull-request events; enabled Maven profile is separate from ordinary tests. | Porcupine is called by designated Go test scenarios; no equivalent course CI configuration was established in this inspection. [R9], [M5], [M6] |

## Differences that affect what can be detected

### Counter versus versioned values

Ratis's counter is a useful first contract: exact increment results and read results can expose stale reads, duplicate increments, missing acknowledged state, and inconsistent ordering. It is not equivalent to a workload of distinct conditional writes. MIT's workers carry a version per key, try a value containing client identity, handle version rejection, and read back state. Its append workload builds a sequence of unique client/iteration entries using Get plus conditional Put. That gives application-level evidence about which writer's value survived and exercises successful and failed conditional updates. [R1], [M4], [M12]

There is also a limitation in the inspected MIT model: its Get step checks only `out.Value == st.Value`. Although the log records Get's returned version and error, that Porcupine step does not validate either. Separate `CheckGet` assertions validate value, version and error in targeted tests, but do not change the concurrent model's acceptance rule. A future Ratis KV model should validate its full declared API output. [M4], [M13]

MIT partitions histories by key because each modeled Get/Put touches exactly one independent key. Ratis deliberately checks its one shared counter as one object. Dividing that history by client, server, Raft term or arbitrary time range would discard the cross-server real-time constraints that found the Ratis read-ordering bug. Per-key decomposition becomes appropriate when Ratis adds truly independent keyed operations; multi-key operations require a model that preserves their dependencies. [M4], [R1]

### Pending and uncertain calls

The MIT recorder appends after a synchronous Clerk operation returns, and its workload runner waits for workers to finish. Its `ErrMaybe` is specifically documented as a Put whose earlier RPC may have succeeded before a later retry returned a version error. The model accepts ErrMaybe in either the matching-version/apply branch or the mismatching-version/no-op branch, according to the candidate state. It is not a general nondeterministic no-op branch at every state, and it does not extend execution beyond the recorded return. That API-specific contract should not be copied as a generic interpretation of a Ratis RPC timeout. [M3], [M1], [M4], [M14]

Ratis records outstanding invocations immediately and uses a conservative general error model: an unknown write can be omitted or applied once until the end of observations. The schema also supports a definitely-failed/no-effect outcome, but the current Java recorder classifies unsuccessful replies/exceptions as unknown. This avoids incorrectly reporting a violation solely because a timed-out write may have committed; growing numbers of unknown writes can increase search ambiguity and make some bugs harder to reject. Keep uncertain operations visible, and only classify a no-effect failure when the API evidence supports it. [R1], [R3]

### Fault timing and intensity

MIT KV generic tests run three rounds, retain the same operation log, check it after each round, and optionally restart the group between rounds. Its partitioner repeatedly chooses random two-way splits until stopped. Sharded tests run client traffic across join/leave or controller partition recovery. Ratis's mini-cluster suite instead isolates individual scenarios: it usually establishes the fault before releasing workers, waits for progress, heals/restarts, and checks the complete history. Its membership-change case separately drives operations while new-voter catch-up is blocked. Both approaches are useful; the current Ratis suite is bounded configuration coverage rather than a sustained randomized nemesis campaign. [M5], [M6], [M8], [R4], [R10]

MIT's simulated network explicitly drops both requests and replies when reliability is disabled and adds short delays. It also implements optional long reply reordering, but no call enabling that option was found in the inspected KV/sharded-KV scenarios; simulator capability is broader than the enabled cases. Ratis uses real gRPC transport plus test-controlled blocking and process faults; the current checker workload does not configure a comparable repeated per-RPC request/reply-loss campaign. Adding controlled lost-reply and delayed-reply cases would particularly exercise retries and ambiguous writes. [M15], [R4], [R7]

Both harnesses now have server processes. Their persistence tests differ: the MIT shutdown path obtains a checkpoint copy of its Persister and then kills the daemon; Ratis's process crash uses `destroyForcibly()` and restarts against the child's storage directory. Ratis also explicitly uses STOP/CONT to test a paused former leader. Its four process configurations currently use COMMIT_INDEX only; snapshot creation before full-cluster crash is exercised in the crash case with leases enabled. The 48-case mini-cluster matrix covers all three read-index types, but mini-cluster `killServer()` is a graceful close, as documented. [M9], [M10], [M11], [R7], [R8], [R11]

### Verdicts and evidence

Ratis correctly preserves valid, invalid and inconclusive as different outcomes for a gating job. The MIT test's one-second timeout deliberately favors finishing the course tests and accepts Unknown. Keep Ratis's stricter behavior when increasing workload size; use bounded campaigns and adequate checker budgets rather than accepting Unknown. The Ratis adapter also rejects malformed histories and checks agreement among process exit status, text verdict, structured result and required reports. [M3], [R1], [R2], [R6]

MIT adds tester annotations to the HTML history. Ratis saves fault events in its history JSON but does not add them as Porcupine visualization annotations, and its event indices convey ordering rather than elapsed durations. Bringing annotated faults and optional elapsed timings into Ratis reports would shorten diagnosis without changing checker precedence semantics. [M3], [M16], [R2], [R3]

The local MIT recorder comments claim a monotonic clock but initialize `t0 = time.Unix(0, 0)`. A Go Time constructed this way has no monotonic reading; `time.Since(t0)` therefore uses wall-clock subtraction. This is a local source caveat, not evidence that any observed course history was misordered. Ratis's locked event indices do not depend on wall-clock adjustments. If borrowing that recorder design, initialize a run origin with `time.Now()` or retain event ordering explicitly. [M3], [G1], [G2], [R3]

## Recommended next steps for Ratis

1. Add a small versioned register/CAS state machine and model, with unique write values, successful/rejected conditional writes, and full response validation. Keep the counter suite for its cheap, precise read-order checks. This extends the operation contract beyond Ratis's current increment/query model. [R1], [M4], [M12]
2. Add a separate longer stress profile with configurable worker counts and repeated partition/heal, leader disruption, delayed reply and lost reply cycles while traffic is active. Retain a small bounded configuration suite for routine CI and preserve Unknown as a failure requiring investigation. [R4], [R7], [M5], [M8], [M15]
3. Annotate faults, leader changes and recoveries in HTML, alongside optional elapsed timestamps for diagnosis. Preserve the recorder's existing event-order contract. [R2], [R3], [M3]
4. Expand process-based coverage to APPLIED_INDEX and REPLIED_INDEX, and make the crash/recovery and snapshot combinations explicit rather than assuming the mini-cluster matrix also represents abrupt process crashes. [R7], [R8]
5. Enable an appropriate bounded robustness selection for pull-request events if it is intended as a required presubmit guarantee. Today a fork's push workflow may execute it, while the PR workflow itself skips it. [R9]

No test or production implementation was changed for this comparison. The investigation used source inspection; it did not benchmark the two checkers or run the unfinished MIT assignment implementation.

## Primary sources

References below point into the exact local checkouts inspected. A link names a starting source line; surrounding function bodies provide the remaining context.

[M1]: /Users/ivan.andika/Documents/Storage/6.5840/src/kvraft1/client.go:27
[M2]: /Users/ivan.andika/Documents/Storage/6.5840/src/shardkv1/client.go:45
[M3]: /Users/ivan.andika/Documents/Storage/6.5840/src/kvtest1/porcupine.go:17
[M4]: /Users/ivan.andika/Documents/Storage/6.5840/src/models1/kv.go:26
[M5]: /Users/ivan.andika/Documents/Storage/6.5840/src/kvraft1/kvraft_test.go:29
[M6]: /Users/ivan.andika/Documents/Storage/6.5840/src/shardkv1/shardkv_test.go:424
[M7]: /Users/ivan.andika/Documents/Storage/6.5840/src/go.mod:5
[M8]: /Users/ivan.andika/Documents/Storage/6.5840/src/kvtest1/kvtest.go:240
[M9]: /Users/ivan.andika/Documents/Storage/6.5840/src/tester1/group.go:231
[M10]: /Users/ivan.andika/Documents/Storage/6.5840/src/tester1/srv.go:69
[M11]: /Users/ivan.andika/Documents/Storage/6.5840/src/tester1/daemonclnt.go:119
[M12]: /Users/ivan.andika/Documents/Storage/6.5840/src/kvtest1/kvtest.go:269
[M13]: /Users/ivan.andika/Documents/Storage/6.5840/src/kvtest1/kvtest.go:115
[M14]: /Users/ivan.andika/Documents/Storage/6.5840/src/kvtest1/kvtest.go:164
[M15]: /Users/ivan.andika/Documents/Storage/6.5840/src/labrpc/labrpc.go:290
[M16]: /Users/ivan.andika/Documents/Storage/6.5840/src/tester1/annotation.go:377
[R1]: /Users/ivan.andika/.codex/worktrees/80c3/ratis-community/dev-support/linearizability-checker/history.go:58
[R2]: /Users/ivan.andika/.codex/worktrees/80c3/ratis-community/dev-support/linearizability-checker/main.go:45
[R3]: /Users/ivan.andika/.codex/worktrees/80c3/ratis-community/ratis-test/src/test/java/org/apache/ratis/robustness/ClientHistory.java:85
[R4]: /Users/ivan.andika/.codex/worktrees/80c3/ratis-community/ratis-test/src/test/java/org/apache/ratis/grpc/TestRobustnessWithGrpc.java:71
[R5]: /Users/ivan.andika/.codex/worktrees/80c3/ratis-community/dev-support/linearizability-checker/go.mod:20
[R6]: /Users/ivan.andika/.codex/worktrees/80c3/ratis-community/ratis-test/src/test/java/org/apache/ratis/robustness/LinearizabilityChecker.java:48
[R7]: /Users/ivan.andika/.codex/worktrees/80c3/ratis-community/ratis-test/src/test/java/org/apache/ratis/robustness/TestRobustnessWithProcesses.java:58
[R8]: /Users/ivan.andika/.codex/worktrees/80c3/ratis-community/ratis-test/src/test/java/org/apache/ratis/robustness/ProcessCluster.java:92
[R9]: /Users/ivan.andika/.codex/worktrees/80c3/ratis-community/.github/workflows/ci.yaml:127
[R10]: /Users/ivan.andika/.codex/worktrees/80c3/ratis-community/ratis-test/src/test/java/org/apache/ratis/grpc/TestRobustnessWithGrpc.java:340
[R11]: /Users/ivan.andika/.codex/worktrees/80c3/ratis-community/dev-support/linearizability-checker/README.md:52
[G1]: /usr/local/go/src/time/time.go:1221
[G2]: /usr/local/go/src/time/time.go:60
