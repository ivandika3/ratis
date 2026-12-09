/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.ratis.examples.filestore;

import org.apache.ratis.BaseTest;
import org.apache.ratis.RaftTestUtil;
import org.apache.ratis.client.RaftClientConfigKeys;
import org.apache.ratis.conf.ConfUtils;
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.grpc.MiniRaftClusterWithGrpc;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.server.impl.MiniRaftCluster;
import org.apache.ratis.statemachine.StateMachine;
import org.apache.ratis.thirdparty.com.google.protobuf.ByteString;
import org.apache.ratis.util.CodeInjectionForTesting;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/** Opt-in end-to-end FileStore workload; see dev-support/append-performance.md. */
@EnabledIfSystemProperty(named = "ratis.benchmark.enabled", matches = "true")
public class TestFileStoreAppendPerformance extends BaseTest implements MiniRaftClusterWithGrpc.FactoryGet {
  private static final String PREFIX = "ratis.benchmark.";
  // BufferedWriteChannel is package-private. Returning false keeps the real force operation enabled.
  private static final String FILE_CHANNEL_FORCE = "BufferedWriteChannel.fileChannelForce";

  @Test
  public void measureAppendPerformance() throws Exception {
    final long bytes = positiveLong("bytes", 32L * 1024 * 1024);
    final int chunkBytes = Math.toIntExact(positiveLong("chunk.bytes", 64 * 1024));
    final int inFlight = Math.toIntExact(positiveLong("inflight", 32));
    final int iterations = Math.toIntExact(positiveLong("iterations", 5));
    final int warmups = Integer.getInteger(PREFIX + "warmups", 1);
    final long delayMillis = Long.getLong(PREFIX + "flush.delay.ms", 0L);
    final long timeoutSeconds = positiveLong("timeout.seconds", 120);
    final boolean compose = Boolean.parseBoolean(System.getProperty(PREFIX + "compose", "true"));
    final boolean sync = Boolean.parseBoolean(System.getProperty(PREFIX + "sync", "false"));
    final String label = System.getProperty(PREFIX + "label", "unspecified");
    Assertions.assertTrue(warmups >= 0 && delayMillis >= 0, "Warmups and flush delay must be nonnegative");
    Assertions.assertTrue(chunkBytes <= FileStoreCommon.MAX_CHUNK_SIZE.getSize(), "Chunk exceeds FileStore limit");

    final RaftProperties properties = getProperties();
    properties.setClass(MiniRaftCluster.STATEMACHINE_CLASS_KEY, FileStoreStateMachine.class, StateMachine.class);
    ConfUtils.setFile(properties::setFile, FileStoreCommon.STATEMACHINE_DIR_KEY,
        new File(getClassTestDir(), "filestore"));
    RaftServerConfigKeys.Log.setAppendEntriesComposeEnabled(properties, compose);
    RaftClientConfigKeys.Async.setOutstandingRequestsMax(properties, Math.max(2, inFlight));

    final int operations = Math.toIntExact((bytes - 1) / chunkBytes + 1);
    final List<byte[]> payloads = new ArrayList<>(operations);
    for (int i = 0; i < operations; i++) {
      final byte[] payload = new byte[(int) Math.min(chunkBytes, bytes - (long) i * chunkBytes)];
      new Random(i).nextBytes(payload);
      payloads.add(payload);
    }
    final AtomicLong forceCalls = new AtomicLong();
    System.out.println("RATIS_APPEND_BENCHMARK_HEADER,label,phase,iteration,compose,flush_delay_ms,sync,bytes,"
        + "chunk_bytes,inflight,operations,acknowledged_operations,acknowledged_bytes,verified_bytes,"
        + "duration_seconds,mib_per_second,p50_ms,p95_ms,p99_ms,force_calls");
    runWithNewCluster(3, cluster -> {
      RaftTestUtil.waitForLeader(cluster);
      if (delayMillis > 0) {
        CodeInjectionForTesting.put(FILE_CHANNEL_FORCE, (local, remote, args) -> {
          forceCalls.incrementAndGet();
          try {
            // Deliberate fault injection simulates slow Raft log fsync on every peer.
            TimeUnit.MILLISECONDS.sleep(delayMillis);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CompletionException(e);
          }
          return false;
        });
      }
      try (FileStoreClient client = new FileStoreClient(cluster.getGroup(), properties)) {
        for (int i = 0; i < warmups; i++) {
          runIteration(client, payloads, bytes, chunkBytes, inFlight, timeoutSeconds, sync, compose,
              delayMillis, forceCalls, label, "warmup", i);
        }
        for (int i = 0; i < iterations; i++) {
          runIteration(client, payloads, bytes, chunkBytes, inFlight, timeoutSeconds, sync, compose,
              delayMillis, forceCalls, label, "measurement", i);
        }
      } finally {
        if (delayMillis > 0) {
          CodeInjectionForTesting.remove(FILE_CHANNEL_FORCE);
        }
      }
    });
  }

  private static void runIteration(FileStoreClient client, List<byte[]> payloads, long bytes, int chunkBytes,
      int inFlight, long timeoutSeconds, boolean sync, boolean compose, long delayMillis, AtomicLong forceCalls,
      String label, String phase, int iteration) throws Exception {
    final String path = phase + "-" + iteration;
    final Semaphore permits = new Semaphore(inFlight);
    final long[] latencies = new long[payloads.size()];
    final AtomicLong acknowledgedBytes = new AtomicLong();
    final AtomicLong acknowledgedOperations = new AtomicLong();
    final List<CompletableFuture<Void>> writes = new ArrayList<>(payloads.size());
    final long initialForceCalls = forceCalls.get();
    final long start = System.nanoTime();
    for (int i = 0; i < payloads.size(); i++) {
      if (!permits.tryAcquire(timeoutSeconds, TimeUnit.SECONDS)) {
        throw new TimeoutException("Timed out waiting for a benchmark write permit");
      }
      final int index = i;
      final byte[] payload = payloads.get(i);
      final long writeStart = System.nanoTime();
      try {
        writes.add(client.writeAsync(path, (long) i * chunkBytes, i + 1 == payloads.size(),
            ByteBuffer.wrap(payload), sync).thenAccept(written -> {
              Assertions.assertEquals(payload.length, written.longValue(), "Acknowledged write length");
              acknowledgedBytes.addAndGet(written);
              acknowledgedOperations.incrementAndGet();
            }).whenComplete((ignored, failure) -> {
              latencies[index] = System.nanoTime() - writeStart;
              permits.release();
            }));
      } catch (RuntimeException | Error e) {
        permits.release();
        throw e;
      }
    }
    CompletableFuture.allOf(writes.toArray(new CompletableFuture<?>[0])).get(timeoutSeconds, TimeUnit.SECONDS);
    final long elapsedNanos = System.nanoTime() - start;
    final long iterationForceCalls = forceCalls.get() - initialForceCalls;
    Assertions.assertEquals(bytes, acknowledgedBytes.get());
    Assertions.assertEquals(payloads.size(), acknowledgedOperations.get());

    // Verification and deletion are outside the write throughput/latency measurement.
    long verifiedBytes = 0;
    for (int i = 0; i < payloads.size(); i++) {
      final byte[] expected = payloads.get(i);
      final ByteString actual = client.read(path, (long) i * chunkBytes, expected.length);
      Assertions.assertEquals(ByteString.copyFrom(expected), actual, "Read-back contents for chunk " + i);
      verifiedBytes += actual.size();
    }
    Assertions.assertEquals(bytes, verifiedBytes);
    client.delete(path);
    Arrays.sort(latencies);
    final double durationSeconds = elapsedNanos / 1_000_000_000.0;
    System.out.printf(Locale.ROOT,
        "RATIS_APPEND_BENCHMARK,%s,%s,%d,%s,%d,%s,%d,%d,%d,%d,%d,%d,%d,%.6f,%.6f,%.6f,%.6f,%.6f,%d%n",
        csv(label), phase, iteration, compose, delayMillis, sync, bytes, chunkBytes, inFlight, payloads.size(),
        acknowledgedOperations.get(), acknowledgedBytes.get(), verifiedBytes, durationSeconds,
        bytes / (1024.0 * 1024) / durationSeconds, percentileMillis(latencies, 0.50),
        percentileMillis(latencies, 0.95), percentileMillis(latencies, 0.99), iterationForceCalls);
  }

  private static long positiveLong(String name, long defaultValue) {
    final long value = Long.getLong(PREFIX + name, defaultValue);
    Assertions.assertTrue(value > 0, name + " must be positive");
    return value;
  }

  private static double percentileMillis(long[] sorted, double percentile) {
    return sorted[Math.max(0, (int) Math.ceil(sorted.length * percentile) - 1)] / 1_000_000.0;
  }

  private static String csv(String value) {
    return '"' + value.replace("\"", "\"\"") + '"';
  }
}
