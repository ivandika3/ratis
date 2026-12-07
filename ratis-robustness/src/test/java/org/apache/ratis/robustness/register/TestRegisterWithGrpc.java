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
package org.apache.ratis.robustness.register;

import org.apache.ratis.examples.register.RegisterCommand;
import org.apache.ratis.examples.register.RegisterStateMachine;
import org.apache.ratis.BaseTest;
import org.apache.ratis.RaftTestUtil;
import org.apache.ratis.client.RaftClient;
import org.apache.ratis.client.RaftClientConfigKeys;
import org.apache.ratis.conf.Parameters;
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.grpc.GrpcConfigKeys;
import org.apache.ratis.grpc.MiniRaftClusterWithGrpc;
import org.apache.ratis.protocol.RaftPeer;
import org.apache.ratis.protocol.RaftPeerId;
import org.apache.ratis.retry.RetryPolicies;
import org.apache.ratis.robustness.ClientHistory;
import org.apache.ratis.robustness.GrpcFaultInjection;
import org.apache.ratis.robustness.LinearizabilityChecker;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.server.RaftServerConfigKeys.Read.ReadIndex.Type;
import org.apache.ratis.server.impl.BlockRequestHandlingInjection;
import org.apache.ratis.server.impl.MiniRaftCluster;
import org.apache.ratis.statemachine.StateMachine;
import org.apache.ratis.util.JavaUtils;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Complete versioned-register histories across contention and repeated, overlapping faults. */
@EnabledIfSystemProperty(named = "ratis.robustness.enabled", matches = "true")
public class TestRegisterWithGrpc extends BaseTest {
  private static final class Phase {
    private final CountDownLatch start = new CountDownLatch(1);
    private final CountDownLatch issued;
    private final CountDownLatch done;
    private final CountDownLatch failedWrite = new CountDownLatch(1);
    private final CountDownLatch healed = new CountDownLatch(1);

    Phase(int workers) {
      issued = new CountDownLatch(workers);
      done = new CountDownLatch(workers);
    }
  }

  static Stream<Arguments> registerModes() {
    return Stream.of(Type.values()).flatMap(type -> Stream.of(false, true).flatMap(lease ->
        Stream.of(1, 8).map(keys -> Arguments.of(type, lease, keys))));
  }

  static Stream<Arguments> campaignModes() {
    final int rounds = Integer.getInteger("ratis.robustness.rounds",
        Boolean.getBoolean("ratis.robustness.stress")? 3 : 1);
    assertTrue(rounds >= 1 && rounds <= 5, "campaign rounds must be between 1 and 5");
    return IntStream.range(0, rounds).boxed().flatMap(round -> Stream.of(Type.values()).flatMap(type ->
        Stream.of(false, true).map(lease -> Arguments.of(round, type, lease))));
  }

  @ParameterizedTest(name = "{0}, lease={1}, keys={2}")
  @MethodSource("registerModes")
  public void testRegisters(Type type, boolean lease, int keys) throws Exception {
    run(type, lease, keys, false, 0);
  }

  @ParameterizedTest(name = "round={0}, {1}, lease={2}")
  @MethodSource("campaignModes")
  public void testCampaign(int round, Type type, boolean lease) throws Exception {
    run(type, lease, Boolean.getBoolean("ratis.robustness.stress")? 8 : 1, true, round);
  }

  private static CompletableFuture<RegisterStateMachine.Reply> send(ClientHistory<RegisterStateMachine.Request, RegisterStateMachine.Reply> history, int worker,
      RaftClient client, RegisterStateMachine.Request request, RaftPeerId peer) {
    return history.record(worker, client.getId().toString(), request, peer == null? "leader" : peer.toString(),
        () -> request.getCommand() == RegisterCommand.GET? client.async().sendReadOnly(request.toMessage(), peer)
            : client.async().send(request.toMessage()));
  }

  private static RaftClient client(MiniRaftCluster cluster) {
    return cluster.createClient(RetryPolicies.retryUpToMaximumCountWithFixedSleep(4, HUNDRED_MILLIS));
  }

  private void run(Type type, boolean lease, int keyCount, boolean campaign, int round) throws Exception {
    final boolean stress = Boolean.getBoolean("ratis.robustness.stress");
    final long baseSeed = Long.getLong("ratis.robustness.seed", 1);
    final long seed = baseSeed + round;
    final int workerCount = Integer.getInteger("ratis.robustness.workers", stress? 10 : 3);
    final int operations = Integer.getInteger("ratis.robustness.operations", stress? 60 : 30);
    final int cycles = campaign? Integer.getInteger("ratis.robustness.cycles", stress? 6 : 3) : 1;
    assertTrue(workerCount >= 2 && workerCount <= 20, "workers must be between 2 and 20");
    assertTrue(operations >= 10 && operations <= 300, "operations must be between 10 and 300");
    assertTrue(cycles >= (campaign? 3 : 1) && cycles <= 12, "campaign cycles must be between 3 and 12");
    assertTrue(operations >= cycles * 4, "Provide at least four operations per cycle");
    final Path report = Paths.get(System.getProperty("ratis.robustness.reports", "target/robustness/histories"))
        .resolve("REGISTER-" + (campaign? "CAMPAIGN" : "CONCURRENT") + "-" + type + "-lease" + lease
            + "-keys" + keyCount + "-seed" + seed + "-" + UUID.randomUUID());
    final ClientHistory<RegisterStateMachine.Request, RegisterStateMachine.Reply> history = new ClientHistory<>(RegisterHistoryAdapter.INSTANCE);
    history.putMetadata("seed", Long.toString(seed));
    history.putMetadata("baseSeed", Long.toString(baseSeed));
    history.putMetadata("round", Integer.toString(round));
    history.putMetadata("readIndex", type.name());
    history.putMetadata("leaderLease", Boolean.toString(lease));
    history.putMetadata("keys", Integer.toString(keyCount));
    history.putMetadata("workers", Integer.toString(workerCount));
    history.putMetadata("operationsPerWorker", Integer.toString(operations));
    history.putMetadata("cycles", Integer.toString(cycles));
    history.putMetadata("revision", System.getProperty("ratis.robustness.revision", "unknown"));
    history.putMetadata("workingTreeDirty", System.getProperty("ratis.robustness.dirty", "unknown"));
    final GrpcFaultInjection faults = new GrpcFaultInjection(history);
    final Parameters parameters = new Parameters();
    GrpcConfigKeys.Server.setServicesCustomizer(parameters, faults);
    final RaftProperties properties = new RaftProperties();
    properties.setClass(MiniRaftCluster.STATEMACHINE_CLASS_KEY, RegisterStateMachine.class, StateMachine.class);
    RaftServerConfigKeys.Read.setOption(properties, RaftServerConfigKeys.Read.Option.LINEARIZABLE);
    RaftServerConfigKeys.Read.ReadIndex.setType(properties, type);
    RaftServerConfigKeys.Read.setLeaderLeaseEnabled(properties, lease);
    RaftClientConfigKeys.Async.Experimental.setSendDummyRequest(properties, true);
    RaftClientConfigKeys.Rpc.setRequestTimeout(properties, ONE_SECOND);
    RaftServerConfigKeys.Snapshot.setAutoTriggerEnabled(properties, false);
    RaftServerConfigKeys.Snapshot.setTriggerWhenStopEnabled(properties, false);
    RaftServerConfigKeys.Snapshot.setCreationGap(properties, 1);
    try (MiniRaftClusterWithGrpc cluster = new MiniRaftClusterWithGrpc(
        new String[]{"s0", "s1", "s2"}, properties, parameters)) {
      cluster.start();
      history.putMetadata("group", cluster.getGroup().toString());
      RaftTestUtil.waitForLeader(cluster);
      exerciseABA(cluster, history);
      exercise(cluster, history, faults, workerCount, operations, keyCount, cycles, campaign, seed);
    } catch (Throwable failure) {
      history.putMetadata("harnessFailure", failure.toString());
      throw failure;
    } finally {
      faults.clear();
      BlockRequestHandlingInjection.getInstance().unblockAll();
      history.write(report);
    }
    assertTrue(history.countSuccessful("get") > 3, "Insufficient successful reads; " + report);
    assertTrue(history.countSuccessful("cas") > 1, "Insufficient CAS coverage; " + report);
    assertEquals(LinearizabilityChecker.Verdict.VALID,
        LinearizabilityChecker.fromSystemProperties().check(report), "See " + report);
  }

  private void exerciseABA(MiniRaftCluster cluster, ClientHistory<RegisterStateMachine.Request, RegisterStateMachine.Reply> history) throws Exception {
    try (RaftClient client = client(cluster)) {
      final long first = send(history, 100, client, RegisterStateMachine.Request.put("key0", "A"), null)
          .get(10, TimeUnit.SECONDS).getVersion();
      send(history, 100, client, RegisterStateMachine.Request.get("key0"), null).get(10, TimeUnit.SECONDS);
      send(history, 100, client, RegisterStateMachine.Request.put("key0", "B"), null).get(10, TimeUnit.SECONDS);
      send(history, 100, client, RegisterStateMachine.Request.put("key0", "A"), null).get(10, TimeUnit.SECONDS);
      final RegisterStateMachine.Reply rejected = send(history, 100, client,
          RegisterStateMachine.Request.cas("key0", "stale", first), null).get(10, TimeUnit.SECONDS);
      assertFalse(rejected.isSuccess(), "ABA must invalidate the original version");
      assertEquals("A", rejected.getValue());
      assertEquals(first + 2, rejected.getVersion());
      assertTrue(send(history, 100, client, RegisterStateMachine.Request.cas("key0", "accepted", first + 2), null)
          .get(10, TimeUnit.SECONDS).isSuccess());
    }
  }

  private void exercise(MiniRaftClusterWithGrpc cluster, ClientHistory<RegisterStateMachine.Request, RegisterStateMachine.Reply> history, GrpcFaultInjection faults,
      int workers, int operations, int keys, int cycles, boolean campaign, long seed) throws Exception {
    final List<Phase> phases = new ArrayList<>();
    final List<Integer> faultModes = new ArrayList<>();
    final Random seeds = new Random(seed);
    final long faultSeed = seeds.nextLong();
    final Random faultRandom = new Random(faultSeed);
    history.putMetadata("faultSeed", Long.toString(faultSeed));
    for (int i = 0; i < cycles; i++) {
      phases.add(new Phase(workers));
      faultModes.add(i % 3);
    }
    Collections.shuffle(faultModes, faultRandom);
    history.putMetadata("faultSchedule", campaign? faultModes.toString() : "[]");
    final List<RaftPeerId> peers = new ArrayList<>();
    for (RaftPeer peer : cluster.getGroup().getPeers()) {
      peers.add(peer.getId());
    }
    final ExecutorService executor = Executors.newFixedThreadPool(workers);
    final List<Future<?>> tasks = new ArrayList<>();
    final List<RaftClient> initialClients = new ArrayList<>();
    final AtomicInteger successfulReads = new AtomicInteger();
    final AtomicInteger acceptedCas = new AtomicInteger();
    final AtomicInteger rejectedCas = new AtomicInteger();
    try {
      for (int worker = 0; worker < workers; worker++) {
        final int id = worker;
        final long workerSeed = seeds.nextLong();
        history.putMetadata("workerSeed." + worker, Long.toString(workerSeed));
        final RaftClient initial = client(cluster);
        initialClients.add(initial);
        send(history, id, initial, RegisterStateMachine.Request.get("key0"), null).get(10, TimeUnit.SECONDS);
        tasks.add(executor.submit(() -> {
          RaftClient current = initial;
          final Random random = new Random(workerSeed);
          final Map<String, Long> versions = new HashMap<>();
          try {
            for (int phaseIndex = 0; phaseIndex < phases.size(); phaseIndex++) {
              final Phase phase = phases.get(phaseIndex);
              phase.start.await();
              try {
                final int phaseOperations = operations / cycles + (phaseIndex < operations % cycles? 1 : 0);
                for (int n = 0; n < phaseOperations; n++) {
                  final int keyIndex = n == 0? (int)Math.floorMod(seed + id + phaseIndex, (long)keys)
                      : n < 4? 0 : random.nextInt(keys);
                  final String key = "key" + keyIndex;
                  final String value = "worker" + id + "-cycle" + phaseIndex + "-op" + n;
                  final int choice = n == 0? 1 : n == 1? 0 : n < 4? 2 : random.nextInt(3);
                  final RegisterStateMachine.Request input = choice == 0? RegisterStateMachine.Request.get(key)
                      : choice == 1? RegisterStateMachine.Request.put(key, value)
                      : RegisterStateMachine.Request.cas(key, value, n == 3? 0 : versions.getOrDefault(key, 0L));
                  final CompletableFuture<RegisterStateMachine.Reply> request = send(history, id, current, input,
                      choice == 0? peers.get(random.nextInt(peers.size())) : null);
                  if (choice != 0) {
                    request.whenComplete((reply, failure) -> {
                      if (failure != null) {
                        phase.failedWrite.countDown();
                      }
                    });
                  }
                  if (n == 0) {
                    phase.issued.countDown();
                  }
                  try {
                    final RegisterStateMachine.Reply reply = request.get(6, TimeUnit.SECONDS);
                    versions.put(key, reply.getVersion());
                    if (choice == 0) {
                      successfulReads.incrementAndGet();
                    } else if (choice == 2) {
                      (reply.isSuccess()? acceptedCas : rejectedCas).incrementAndGet();
                    }
                  } catch (ExecutionException | TimeoutException e) {
                    request.cancel(false);
                    current.close();
                    // Keep at most one unresolved call per worker during an outage.
                    phase.healed.await();
                    current = client(cluster);
                  }
                }
              } finally {
                phase.done.countDown();
              }
            }
          } finally {
            current.close();
          }
          return null;
        }));
      }
      for (int cycle = 0; cycle < cycles; cycle++) {
        final Phase phase = phases.get(cycle);
        final int mode = faultModes.get(cycle);
        final List<RaftPeerId> blocked = new ArrayList<>();
        RaftPeerId stopped = null;
        long stoppedSnapshotIndex = -1;
        final int before = faults.getInjectedCount();
        if (campaign) {
          history.fault("cycle-start", "cycle=" + cycle + ", mode=" + mode);
          final int delayMillis = 50 + faultRandom.nextInt(201);
          if (mode == 0) {
            faults.loseNextWriteReply();
          } else if (mode == 1) {
            faults.delayNextRequest(delayMillis);
          } else {
            faults.delayNextReply(delayMillis);
          }
          final RaftPeerId leader = RaftTestUtil.waitForLeader(cluster).getId();
          if (mode == 2) {
            final long snapshot = cluster.getDivision(leader).getStateMachine().takeSnapshot();
            stoppedSnapshotIndex = snapshot;
            history.fault("snapshot", leader + ", index=" + snapshot);
            history.fault("stop", leader.toString());
            cluster.killServer(leader);
            stopped = leader;
          } else {
            final List<RaftPeerId> partitionPeers = new ArrayList<>(peers);
            Collections.shuffle(partitionPeers, faultRandom);
            for (RaftPeerId peer : partitionPeers) {
              if (!peer.equals(leader) && (mode == 1 || blocked.isEmpty())) {
                blocked.add(peer);
                BlockRequestHandlingInjection.getInstance().blockRequestor(peer.toString());
                BlockRequestHandlingInjection.getInstance().blockReplier(peer.toString());
              }
            }
            history.fault(mode == 1? "lose-quorum" : "isolate", blocked.toString());
          }
        }
        phase.start.countDown();
        assertTrue(phase.issued.await(10, TimeUnit.SECONDS), "Workers did not issue phase requests");
        if (campaign) {
          if (mode == 1) {
            assertTrue(phase.failedWrite.await(10, TimeUnit.SECONDS), "No uncertain write during quorum loss");
          }
          if (mode == 0) {
            JavaUtils.attempt(() -> assertTrue(faults.getInjectedCount() > before
                || phase.failedWrite.getCount() == 0), 100, HUNDRED_MILLIS, "write during isolation", LOG);
          }
          BlockRequestHandlingInjection.getInstance().unblockAll();
          history.fault("heal", blocked.toString());
          if (stopped != null) {
            final RaftPeerId previousLeader = stopped;
            JavaUtils.attempt(() -> {
              assertTrue(cluster.getLeader() != null && cluster.getLeader().getInfo().isLeaderReady()
                  && !previousLeader.equals(cluster.getLeader().getId()), "No replacement leader yet");
            }, 100, HUNDRED_MILLIS, "replacement leader during register campaign", LOG);
            history.fault("leader-elected", cluster.getLeader().getId().toString());
            history.fault("restart", stopped.toString());
            cluster.restartServer(stopped, false);
            assertTrue(cluster.getDivision(stopped).getStateMachine().getLatestSnapshot() != null);
            assertTrue(cluster.getDivision(stopped).getStateMachine().getLatestSnapshot().getIndex()
                >= stoppedSnapshotIndex, "Restart did not load the required register snapshot");
          }
        }
        if (campaign) {
          // RPCs can still fail while peers learn the replacement leader after connectivity is restored.
          // Establish readiness before releasing workers, rather than creating many ambiguous calls.
          requireProgress(cluster, history, peers, keys, "cycle" + cycle + "-healed");
        }
        phase.healed.countDown();
        if (campaign) {
          JavaUtils.attempt(() -> assertTrue(faults.getInjectedCount() > before),
              100, HUNDRED_MILLIS, "RPC fault actually injected", LOG);
        }
        assertTrue(phase.done.await(40, TimeUnit.SECONDS), "Workers did not finish after healing");
        requireProgress(cluster, history, peers, keys, "cycle" + cycle + "-complete");
      }
      for (Future<?> task : tasks) {
        task.get(10, TimeUnit.SECONDS);
      }
      assertTrue(successfulReads.get() > 0, "Concurrent workers completed no reads");
      assertTrue(acceptedCas.get() > 0, "Concurrent workers completed no accepted CAS");
      assertTrue(rejectedCas.get() > 0, "Concurrent workers completed no rejected CAS");
    } finally {
      history.putMetadata("workloadSuccessfulReads", successfulReads.toString());
      history.putMetadata("workloadAcceptedCas", acceptedCas.toString());
      history.putMetadata("workloadRejectedCas", rejectedCas.toString());
      faults.clear();
      BlockRequestHandlingInjection.getInstance().unblockAll();
      phases.forEach(phase -> {
        phase.start.countDown();
        phase.healed.countDown();
      });
      executor.shutdownNow();
      for (RaftClient initial : initialClients) {
        initial.close();
      }
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "Workload workers did not stop");
    }
  }
  private void requireProgress(MiniRaftCluster cluster, ClientHistory<RegisterStateMachine.Request, RegisterStateMachine.Reply> history, List<RaftPeerId> peers,
      int keys, String value) throws Exception {
    JavaUtils.attempt(() -> {
      try (RaftClient recovery = client(cluster)) {
        send(history, 101, recovery, RegisterStateMachine.Request.put("recovery", value), null)
            .get(5, TimeUnit.SECONDS);
      }
    }, 20, HUNDRED_MILLIS, "write after recovery", LOG);
    for (RaftPeerId peer : peers) {
      JavaUtils.attempt(() -> {
        try (RaftClient reader = client(cluster)) {
          for (int key = 0; key < keys; key++) {
            send(history, 102, reader, RegisterStateMachine.Request.get("key" + key), peer).get(5, TimeUnit.SECONDS);
          }
        }
      }, 20, HUNDRED_MILLIS, "read after recovery through " + peer, LOG);
    }
  }

}
