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

# Append performance comparison

`TestFileStoreAppendPerformance` is an opt-in, three-peer gRPC FileStore workload using the existing `FileStoreStateMachine` and `FileStoreClient.writeAsync` path. It writes one file in bounded concurrent chunks, checks every acknowledged length, reads every chunk back against deterministic contents, and deletes the file. Only the write submission and completion interval is timed; data generation, reads, deletion, startup, and leader election are outside that interval. Per-write latency starts after the harness obtains an in-flight permit and includes the client call, client-side queuing, replication, and completion callback. This is a closed-loop workload and does not measure open-loop overload latency.

The class is disabled unless explicitly enabled. Example:

```sh
mvn -pl ratis-examples -am -Dtest=TestFileStoreAppendPerformance \
  -Dratis.benchmark.enabled=true -Dratis.benchmark.label=current \
  -Dratis.benchmark.compose=true -Dratis.benchmark.flush.delay.ms=0 test
```

Use the same JDK, Maven settings, filesystem, logging configuration, harness source, and workload properties for every revision. Run benchmarks sequentially, with no concurrent builds or other intentional load. Record the hardware, filesystem, JVM version, and full source revision with the results. Do not compare observations from different chunk sizes, concurrency limits, delay settings, or sync settings as if they were the same workload. Consider alternating revision execution order and repeating whole JVM runs to expose machine/cache/JIT noise.

| System property suffix (`ratis.benchmark.`) | Default | Meaning |
| --- | --- | --- |
| `enabled` | unset | Must be `true` to run. |
| `label` | `unspecified` | Source revision/scenario label included in CSV. |
| `compose` | `true` | `RaftServerConfigKeys.Log` append composition flag. |
| `bytes` | `33554432` | Bytes per iteration (32 MiB). |
| `chunk.bytes` | `65536` | Bytes per write (64 KiB). |
| `inflight` | `32` | Maximum harness writes awaiting completion. |
| `warmups` | `1` | Warmup iterations, reported separately. |
| `iterations` | `5` | Measurement iterations. |
| `sync` | `false` | FileStore per-chunk data sync request; Raft still uses its normal durability rules. |
| `flush.delay.ms` | `0` | Optional added delay before each actual Raft log `FileChannel.force` on every peer. |
| `timeout.seconds` | `120` | Deadlock/failure guard for permits and completion, not a performance threshold. |

The slow-flush mode uses the existing `BufferedWriteChannel.fileChannelForce` injection point and returns `false` so the real force still executes. It affects all three peers in the same JVM. It is controlled latency injection, not a physical disk bandwidth model, isolated follower disk, or Ozone storage simulator. Run both `flush.delay.ms=0` and a documented nonzero value (for example `10`) for every comparison. `force_calls` counts injected calls during the timed interval; it is zero in normal mode, not a count of actual normal-mode fsyncs. Do not run this JVM-global injection concurrently with other tests.

Each successful iteration prints a `RATIS_APPEND_BENCHMARK,` CSV row. The header is prefixed `RATIS_APPEND_BENCHMARK_HEADER,`. Rows report the label, warmup/measurement phase, iteration, compose/delay/sync settings, byte/chunk/in-flight counts, attempted and acknowledged operations, acknowledged and verified bytes, write duration, MiB/s, per-write nearest-rank p50/p95/p99 milliseconds, and injected force calls. Any failed write, unexpected acknowledgement length, or read mismatch fails the test. Performance values have no hard pass/fail assertions. Preserve all measurement rows and compare their distributions; do not report only the fastest run or treat warmups as measurements.

For the RATIS-2847 restructuring gate, copy the identical harness into isolated source archives and compare this matrix, each with normal and slow flush:

| Source | Composition |
| --- | --- |
| Existing fix `bd543b09e` | `true` and `false` |
| Pre-fix baseline `8cda2a30c` | `false` (the prior direct append path) |
| Current restructuring | `true` and `false` |

The pre-fix source is a performance baseline only: successful FileStore writes in this workload do not establish its safety under delayed stale append races. Run the deterministic correctness suite separately. Archive sources in a temporary directory rather than changing the active checkout while another process is using it. Include the copied harness and source diff in the evidence so each run is reproducible.

These results are local comparative evidence for this workload. A three-peer single-host FileStore cluster does not reproduce Ozone's data pipeline, deployment topology, hardware, payload distributions, or production concurrency. A claim of Ozone parity requires the actual Ozone workload and representative deployment. This harness does not directly collect server-monitor hold/block time, election responsiveness, or heartbeat latency; JFR monitor events and existing server metrics are useful additional profiling when evaluating those effects.
