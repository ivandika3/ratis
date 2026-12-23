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

# RATIS-2847 local benchmark results

Measured on 2026-12-09. All ten scenarios passed, including all writes and readback checks. Each scenario used one warmup and five measurement iterations. All 60 iterations acknowledged 512 operations and verified all 32 MiB; 50 iterations contribute to the summary below.

## Environment and source identity

- Apple M4 Pro, 14 logical CPUs, 24 GiB RAM; macOS 26.5, arm64.
- Temurin OpenJDK 21.0.11+10-LTS; tests compiled for Java 8. Default Maven test heap limit 2 GiB, JaCoCo enabled identically.
- Same local Data volume (`/dev/disk3s5`) for all sources; pre-fix and existing-fix source archives under `/private/tmp`, restructuring in the active checkout. No concurrent benchmark or build was run.
- Three-peer, single-JVM gRPC FileStore cluster; 32 MiB per iteration, 64 KiB chunks, 32 maximum outstanding harness writes, FileStore chunk sync=false, default Raft storage durability settings. All scenarios use the same logging configuration and test harness.
- Normal mode adds no delay; slow mode injects 10 ms before each real Raft log file force on every peer. This changes batching as well as latency and is not a physical slow-disk or Ozone simulator.
- Pre-fix source: `8cda2a30cd7d911973cccf8378c1560e574a23b6` (`original`, compose=false).
- Existing fix: `bd543b09e3c45b2c36bdbf7d92699e517307168d` (`fixed`, both compose settings).
- Restructuring: `RATIS-2847-RESTRUCTURING`, based on the same existing-fix commit, plus the uncommitted production diff identified below. Production source did not change during its benchmark runs.

Harness SHA-256: `c4930ed0869cb83a2943a476f935e40c1f580066103ffc85d0a8a61a187fb78f`.

Production diff SHA-256 (`git diff HEAD -- ratis-server/src/main ratis-server-api/src/main`): `2dbe5b72639cd312b88724b86d21e5e561c0b4c91848accde21f12cf19308ffa`.

The copied harness hashes match in all three source trees. Files changed by the restructuring were checked against the corresponding commit versions in both baseline archives.

## Measurements

Throughput is the median and full range of the five measured iterations. Latency columns are the median of each iteration's nearest-rank percentile; they are not percentiles pooled across all operations. Warmups are excluded from this table and retained in the raw data.

| Scenario | Median MiB/s | MiB/s range | Median p50 ms | Median p95 ms | Median p99 ms |
| --- | ---: | ---: | ---: | ---: | ---: |
| original-false-normal | 13.39 | 10.35–17.33 | 160.71 | 263.01 | 286.84 |
| original-false-slow | 31.46 | 16.84–44.47 | 47.17 | 150.80 | 168.75 |
| fixed-true-normal | 12.89 | 8.39–14.04 | 144.74 | 244.16 | 257.77 |
| fixed-true-slow | 10.39 | 9.36–12.13 | 185.46 | 235.27 | 271.34 |
| fixed-false-normal | 14.44 | 13.50–16.05 | 147.81 | 179.31 | 204.28 |
| fixed-false-slow | 55.16 | 49.98–57.21 | 34.14 | 43.14 | 46.68 |
| restructuring-true-normal | 16.05 | 13.18–17.05 | 135.87 | 187.95 | 196.08 |
| restructuring-true-slow | 53.66 | 49.82–56.53 | 35.20 | 44.08 | 58.49 |
| restructuring-false-normal | 14.74 | 14.60–21.50 | 143.11 | 176.57 | 187.54 |
| restructuring-false-slow | 55.33 | 52.76–58.17 | 33.21 | 41.95 | 44.54 |

The restructuring's normal-mode medians are 16.05 MiB/s (compose=true) and 14.74 MiB/s (compose=false), compared with 14.44 MiB/s for the fastest existing-path median in this run. Measured throughput ranges overlap. Under injected delay, compare both restructuring modes with the existing fix's compose=false path; the old compose=true path remains much slower in this workload.

These samples show no large throughput penalty in this local workload. They do not establish statistical equivalence: there is only one JVM run per scenario, runs used a fixed order, and normal-mode variation is substantial. The composed restructuring preserves persistence overlap; it does not reproduce the old full-durability serialization. The composition flag remains available. Flag retirement still requires repeated comparisons within measured variation and representative Ozone/deployment evidence.

Injected-delay throughput can exceed normal-mode throughput because delay changes batching and the number of file forces. Do not interpret that as evidence that slower storage improves production performance. Normal mode reports `force_calls=0` because the injection counter is disabled, not because no file forces occurred. The workload does not directly measure monitor contention, heartbeat latency, election responsiveness, or unbounded overload.

## Reproduction and retained evidence

Use the identical harness and commands in [append-performance.md](append-performance.md). Run each revision sequentially with compose/delay values matching its label. Logs from this execution are `/private/tmp/RATIS-2847-benchmark-<scenario>.log`; per-scenario raw rows are retained under the same prefix with `.csv`. The source patch and metadata are `/private/tmp/RATIS-2847-benchmark-production.patch` and `/private/tmp/RATIS-2847-benchmark-metadata.json`. Temporary artifacts may not survive system cleanup; the complete CSV rows are copied below.

The earlier file named `RATIS-2847-performance-original-false-normal.log` was a mislabeled active-checkout smoke run and is excluded from every result here. The actual baseline uses the `RATIS-2847-benchmark-` prefix and isolated archive.

## Raw data, including warmups

```csv
label,phase,iteration,compose,flush_delay_ms,sync,bytes,chunk_bytes,inflight,operations,acknowledged_operations,acknowledged_bytes,verified_bytes,duration_seconds,mib_per_second,p50_ms,p95_ms,p99_ms,force_calls
original-false-normal,warmup,0,false,0,false,33554432,65536,32,512,512,33554432,33554432,2.380295,13.443711,142.605916,249.326084,277.848666,0
original-false-normal,measurement,0,false,0,false,33554432,65536,32,512,512,33554432,33554432,3.092564,10.347403,169.096459,631.258042,663.927084,0
original-false-normal,measurement,1,false,0,false,33554432,65536,32,512,512,33554432,33554432,2.390283,13.387537,168.288417,201.297834,222.781959,0
original-false-normal,measurement,2,false,0,false,33554432,65536,32,512,512,33554432,33554432,1.846873,17.326580,104.025083,204.461709,243.880417,0
original-false-normal,measurement,3,false,0,false,33554432,65536,32,512,512,33554432,33554432,2.153416,14.860113,91.896667,593.439625,682.296833,0
original-false-normal,measurement,4,false,0,false,33554432,65536,32,512,512,33554432,33554432,2.677087,11.953291,160.712708,263.015000,286.838625,0
original-false-slow,warmup,0,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.964480,33.178516,47.645416,93.903708,118.629042,129
original-false-slow,measurement,0,false,10,false,33554432,65536,32,512,512,33554432,33554432,1.023560,31.263444,41.981875,214.736375,329.500917,109
original-false-slow,measurement,1,false,10,false,33554432,65536,32,512,512,33554432,33554432,1.017190,31.459204,50.853167,109.307750,111.136625,112
original-false-slow,measurement,2,false,10,false,33554432,65536,32,512,512,33554432,33554432,1.900712,16.835794,57.924833,444.222916,484.453875,108
original-false-slow,measurement,3,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.975715,32.796458,47.173917,150.799834,168.745750,101
original-false-slow,measurement,4,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.719547,44.472443,36.101792,75.312791,82.334083,97
fixed-true-normal,warmup,0,true,0,false,33554432,65536,32,512,512,33554432,33554432,4.422254,7.236129,233.253125,702.789334,806.844875,0
fixed-true-normal,measurement,0,true,0,false,33554432,65536,32,512,512,33554432,33554432,2.359149,13.564215,144.737459,186.577958,189.213541,0
fixed-true-normal,measurement,1,true,0,false,33554432,65536,32,512,512,33554432,33554432,3.815314,8.387252,191.059417,536.082708,563.368667,0
fixed-true-normal,measurement,2,true,0,false,33554432,65536,32,512,512,33554432,33554432,2.553442,12.532104,159.849083,206.351125,212.069750,0
fixed-true-normal,measurement,3,true,0,false,33554432,65536,32,512,512,33554432,33554432,2.482579,12.889823,139.942417,244.162625,257.766917,0
fixed-true-normal,measurement,4,true,0,false,33554432,65536,32,512,512,33554432,33554432,2.279133,14.040425,115.170542,598.727208,602.626042,0
fixed-true-slow,warmup,0,true,10,false,33554432,65536,32,512,512,33554432,33554432,3.488776,9.172272,208.547917,248.011584,268.546792,569
fixed-true-slow,measurement,0,true,10,false,33554432,65536,32,512,512,33554432,33554432,3.418522,9.360770,205.454416,279.631291,308.104167,558
fixed-true-slow,measurement,1,true,10,false,33554432,65536,32,512,512,33554432,33554432,3.079593,10.390982,182.939209,292.761666,353.282500,485
fixed-true-slow,measurement,2,true,10,false,33554432,65536,32,512,512,33554432,33554432,3.082050,10.382700,185.461209,213.678791,271.343417,510
fixed-true-slow,measurement,3,true,10,false,33554432,65536,32,512,512,33554432,33554432,3.040060,10.526107,187.865875,235.270125,241.518750,494
fixed-true-slow,measurement,4,true,10,false,33554432,65536,32,512,512,33554432,33554432,2.638766,12.126882,162.860708,202.991708,221.254250,437
fixed-false-normal,warmup,0,false,0,false,33554432,65536,32,512,512,33554432,33554432,1.889491,16.935778,103.968417,232.395500,283.971625,0
fixed-false-normal,measurement,0,false,0,false,33554432,65536,32,512,512,33554432,33554432,2.215633,14.442822,147.986666,197.883666,206.970208,0
fixed-false-normal,measurement,1,false,0,false,33554432,65536,32,512,512,33554432,33554432,1.993264,16.054072,144.207500,167.934875,176.135209,0
fixed-false-normal,measurement,2,false,0,false,33554432,65536,32,512,512,33554432,33554432,2.302719,13.896617,147.811125,197.871041,204.277667,0
fixed-false-normal,measurement,3,false,0,false,33554432,65536,32,512,512,33554432,33554432,2.370507,13.499220,156.881542,179.305583,183.782125,0
fixed-false-normal,measurement,4,false,0,false,33554432,65536,32,512,512,33554432,33554432,2.008559,15.931818,138.012708,176.626000,209.761834,0
fixed-false-slow,warmup,0,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.964879,33.164795,42.542625,270.542042,295.059375,138
fixed-false-slow,measurement,0,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.567924,56.345522,34.140000,41.254584,45.602875,100
fixed-false-slow,measurement,1,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.596045,53.687267,35.873583,42.789917,54.586000,98
fixed-false-slow,measurement,2,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.559318,57.212512,32.675292,43.143167,44.971000,98
fixed-false-slow,measurement,3,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.640290,49.977354,34.326250,63.824750,92.764958,102
fixed-false-slow,measurement,4,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.580140,55.159072,34.096333,44.191958,46.679041,98
restructuring-true-normal,warmup,0,true,0,false,33554432,65536,32,512,512,33554432,33554432,2.005497,15.956146,127.037000,178.664167,191.851291,0
restructuring-true-normal,measurement,0,true,0,false,33554432,65536,32,512,512,33554432,33554432,2.210286,14.477766,150.140667,187.952500,196.076250,0
restructuring-true-normal,measurement,1,true,0,false,33554432,65536,32,512,512,33554432,33554432,2.427329,13.183215,149.964291,266.603125,285.019292,0
restructuring-true-normal,measurement,2,true,0,false,33554432,65536,32,512,512,33554432,33554432,1.949363,16.415620,135.867250,176.432709,188.295250,0
restructuring-true-normal,measurement,3,true,0,false,33554432,65536,32,512,512,33554432,33554432,1.877110,17.047480,126.930792,177.027083,185.940541,0
restructuring-true-normal,measurement,4,true,0,false,33554432,65536,32,512,512,33554432,33554432,1.993208,16.054521,127.653250,387.579000,392.917709,0
restructuring-true-slow,warmup,0,true,10,false,33554432,65536,32,512,512,33554432,33554432,0.652193,49.065228,34.461208,66.014792,84.144042,106
restructuring-true-slow,measurement,0,true,10,false,33554432,65536,32,512,512,33554432,33554432,0.596352,53.659614,35.198167,44.080167,48.440875,103
restructuring-true-slow,measurement,1,true,10,false,33554432,65536,32,512,512,33554432,33554432,0.566043,56.532845,32.739250,42.202166,58.488375,97
restructuring-true-slow,measurement,2,true,10,false,33554432,65536,32,512,512,33554432,33554432,0.581527,55.027512,36.236083,41.036291,42.034291,96
restructuring-true-slow,measurement,3,true,10,false,33554432,65536,32,512,512,33554432,33554432,0.642324,49.819111,35.821083,47.041792,86.393666,103
restructuring-true-slow,measurement,4,true,10,false,33554432,65536,32,512,512,33554432,33554432,0.596611,53.636278,33.505250,49.172959,66.675000,106
restructuring-false-normal,warmup,0,false,0,false,33554432,65536,32,512,512,33554432,33554432,1.874900,17.067576,102.024083,243.495125,310.234208,0
restructuring-false-normal,measurement,0,false,0,false,33554432,65536,32,512,512,33554432,33554432,2.191232,14.603656,149.934666,192.423709,205.184041,0
restructuring-false-normal,measurement,1,false,0,false,33554432,65536,32,512,512,33554432,33554432,2.187874,14.626074,150.298417,176.574042,191.866584,0
restructuring-false-normal,measurement,2,false,0,false,33554432,65536,32,512,512,33554432,33554432,2.074693,15.423969,143.112459,172.998292,180.831417,0
restructuring-false-normal,measurement,3,false,0,false,33554432,65536,32,512,512,33554432,33554432,1.488105,21.503858,119.811416,153.746792,160.873875,0
restructuring-false-normal,measurement,4,false,0,false,33554432,65536,32,512,512,33554432,33554432,2.171356,14.737337,141.338959,177.335041,187.540166,0
restructuring-false-slow,warmup,0,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.747556,42.806153,37.968666,81.820416,103.582000,115
restructuring-false-slow,measurement,0,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.574433,55.707086,33.436625,42.789875,46.223083,100
restructuring-false-slow,measurement,1,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.599119,53.411730,33.212542,40.505292,44.536458,104
restructuring-false-slow,measurement,2,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.578347,55.330069,32.168333,44.515916,73.318125,103
restructuring-false-slow,measurement,3,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.606560,52.756558,36.954792,41.950250,42.663166,97
restructuring-false-slow,measurement,4,false,10,false,33554432,65536,32,512,512,33554432,33554432,0.550066,58.174806,32.365458,40.095125,43.551292,96
```
