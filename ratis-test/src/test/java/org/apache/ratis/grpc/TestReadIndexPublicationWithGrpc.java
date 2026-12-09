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
package org.apache.ratis.grpc;

import org.apache.ratis.BaseTest;
import org.apache.ratis.RaftTestUtil;
import org.apache.ratis.ReadOnlyRequestTests.CounterStateMachine;
import org.apache.ratis.client.RaftClient;
import org.apache.ratis.client.RaftClientConfigKeys;
import org.apache.ratis.client.impl.ClientProtoUtils;
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.grpc.server.GrpcServicesImpl;
import org.apache.ratis.proto.RaftProtos.ReadIndexReplyProto;
import org.apache.ratis.proto.RaftProtos.ReadIndexRequestProto;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.protocol.RaftClientReply;
import org.apache.ratis.protocol.RaftPeerId;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.server.RaftServerConfigKeys.Read.ReadIndex.Type;
import org.apache.ratis.server.impl.RaftServerTestUtil;
import org.apache.ratis.server.protocol.TermIndex;
import org.apache.ratis.statemachine.TransactionContext;
import org.apache.ratis.statemachine.impl.BaseStateMachine;
import org.apache.ratis.util.CodeInjectionForTesting;
import org.apache.ratis.util.JavaUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.apache.ratis.ReadOnlyRequestTests.INCREMENT;
import static org.apache.ratis.ReadOnlyRequestTests.QUERY;
import static org.apache.ratis.ReadOnlyRequestTests.assertReplyExact;
import static org.apache.ratis.server.RaftServerConfigKeys.Read.Option.LINEARIZABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestReadIndexPublicationWithGrpc extends BaseTest implements MiniRaftClusterWithGrpc.FactoryGet {
  private final RaftProperties properties = new RaftProperties();

  @Override
  public RaftProperties getProperties() {
    return properties;
  }

  @BeforeEach
  public void setup() {
    setStateMachine(BlockingStateMachine.class);
    RaftServerConfigKeys.Read.setOption(properties, LINEARIZABLE);
    RaftServerConfigKeys.Read.setLeaderLeaseEnabled(properties, false);
    RaftServerConfigKeys.Log.setLogMetadataEnabled(properties, true);
    RaftClientConfigKeys.Async.Experimental.setSendDummyRequest(properties, true);
  }

  @ParameterizedTest
  @EnumSource(Type.class)
  public void testFollowerReadBeforeLeaderRead(Type readIndexType) throws Exception {
    RaftServerConfigKeys.Read.ReadIndex.setType(properties, readIndexType);
    runWithNewCluster(3, cluster -> {
      final RaftServer.Division leader = RaftTestUtil.waitForLeader(cluster);
      final BlockingStateMachine stateMachine = (BlockingStateMachine)leader.getStateMachine();
      final RaftServer.Division follower = cluster.getFollowers().get(0);
      final RaftPeerId followerId = follower.getId();
      final CompletableFuture<Void> applyGate = new CompletableFuture<>();
      try (RaftClient writer = cluster.createClient(leader.getId());
           RaftClient leaderReader = cluster.createClient(leader.getId());
           RaftClient followerReader = cluster.createClient(followerId)) {
        assertReplyExact(0, leaderReader.async().sendReadOnly(QUERY, leader.getId()).get(10, TimeUnit.SECONDS));
        assertReplyExact(0, followerReader.async().sendReadOnly(QUERY, followerId).get(10, TimeUnit.SECONDS));
        stateMachine.applyGate = applyGate;
        try {
          final CompletableFuture<RaftClientReply> write = writer.async().send(INCREMENT);
          final long writeIndex = stateMachine.applyEntered.get(10, TimeUnit.SECONDS);
          final long metadataIndex = writeIndex + 1;
          JavaUtils.attempt(() -> assertTrue(follower.getRaftLog().getFlushIndex() >= metadataIndex),
              100, HUNDRED_MILLIS, "follower persisted metadata", LOG);
          assertTrue(follower.getRaftLog().get(metadataIndex).hasMetadataEntry());
          assertTrue(follower.getRaftLog().get(metadataIndex).getMetadataEntry().getCommitIndex() >= writeIndex);
          assertEquals(0, stateMachine.getCount());
          assertTrue(stateMachine.getLastAppliedTermIndex().getIndex() < writeIndex);
          assertFalse(write.isDone());

          // Recovery can apply entries beyond the commit index advertised in AppendEntries.
          final RaftServer.Division restarted = cluster.restartServer(followerId, false);
          JavaUtils.attempt(() -> assertEquals(1, ((CounterStateMachine)restarted.getStateMachine()).getCount()),
              100, HUNDRED_MILLIS, "follower applied recovered commit index", LOG);
          assertEquals(leader.getId(), RaftTestUtil.waitForLeader(cluster).getId());
          JavaUtils.attempt(() -> assertEquals(leader.getId(), restarted.getInfo().getLeaderId()),
              100, HUNDRED_MILLIS, "follower learned leader", LOG);

          final CompletableFuture<RaftClientReply> followerRead =
              followerReader.async().sendReadOnly(QUERY, followerId);
          boolean completed = false;
          try {
            assertReplyExact(1, followerRead.get(readIndexType == Type.APPLIED_INDEX ? 1 : 10, TimeUnit.SECONDS));
            completed = true;
          } catch (TimeoutException ignored) {
            // APPLIED_INDEX may wait for the leader to reach the follower's applied index.
            assertEquals(Type.APPLIED_INDEX, readIndexType);
          }
          assertEquals(0, stateMachine.getCount());
          assertFalse(write.isDone());

          if (completed) {
            final CompletableFuture<RaftClientReply> leaderRead =
                leaderReader.async().sendReadOnly(QUERY, leader.getId());
            assertThrows(TimeoutException.class, () -> leaderRead.get(1, TimeUnit.SECONDS),
                "A completed follower read must prevent the leader from returning older state");
            applyGate.complete(null);
            assertReplyExact(1, leaderRead.get(10, TimeUnit.SECONDS));
          } else {
            applyGate.complete(null);
          }
          assertReplyExact(1, followerRead.get(10, TimeUnit.SECONDS));
          assertReplyExact(1, leaderReader.async().sendReadOnly(QUERY, leader.getId()).get(10, TimeUnit.SECONDS));
          assertReplyExact(1, write.get(10, TimeUnit.SECONDS));
        } finally {
          applyGate.complete(null);
        }
      }
    });
  }

  @ParameterizedTest
  @EnumSource(Type.class)
  public void testNormalReadsDoNotPublishAgain(Type readIndexType) throws Exception {
    RaftServerConfigKeys.Read.ReadIndex.setType(properties, readIndexType);
    RaftServerConfigKeys.Log.setLogMetadataEnabled(properties, false);
    runWithNewCluster(3, cluster -> {
      final RaftServer.Division leader = RaftTestUtil.waitForLeader(cluster);
      final RaftPeerId followerId = cluster.getFollowers().get(0).getId();
      try (RaftClient writer = cluster.createClient(leader.getId());
           RaftClient leaderReader = cluster.createClient(leader.getId());
           RaftClient followerReader = cluster.createClient(followerId)) {
        assertReplyExact(0, leaderReader.async().sendReadOnly(QUERY, leader.getId()).get(10, TimeUnit.SECONDS));
        assertReplyExact(0, followerReader.async().sendReadOnly(QUERY, followerId).get(10, TimeUnit.SECONDS));
        final AtomicInteger readIndexRequests = new AtomicInteger();
        CodeInjectionForTesting.put(GrpcServicesImpl.GRPC_SEND_SERVER_REQUEST, (localId, remoteId, args) -> {
          if (args.length > 0 && args[0] instanceof ReadIndexRequestProto) {
            readIndexRequests.incrementAndGet();
          }
          return false;
        });
        try {
          for (int i = 1; i <= 5; i++) {
            assertReplyExact(i, writer.async().send(INCREMENT).get(10, TimeUnit.SECONDS));
            assertReplyExact(i, leaderReader.async().sendReadOnly(QUERY, leader.getId()).get(10, TimeUnit.SECONDS));
            assertEquals(Integer.toString(i), leader.readOnlyAsync(QUERY)
                .get(10, TimeUnit.SECONDS).getContent().toStringUtf8());
            assertReplyExact(i, followerReader.async().sendReadOnly(QUERY, followerId).get(10, TimeUnit.SECONDS));
            assertEquals(i, readIndexRequests.get(), "Each follower read needs only its initial ReadIndex RPC");
          }
        } finally {
          CodeInjectionForTesting.put(GrpcServicesImpl.GRPC_SEND_SERVER_REQUEST,
              MiniRaftClusterWithGrpc.SEND_SERVER_REQUEST_INJECTION);
        }
      }
    });
  }

  @Test
  public void testAppliedIndexPublicationWaitsForEarlierApplication() throws Exception {
    setStateMachine(AsyncStateMachine.class);
    RaftServerConfigKeys.Read.ReadIndex.setType(properties, Type.APPLIED_INDEX);
    RaftServerConfigKeys.Log.setLogMetadataEnabled(properties, false);
    runWithNewCluster(3, cluster -> {
      final RaftServer.Division leader = RaftTestUtil.waitForLeader(cluster);
      final AsyncStateMachine leaderState = (AsyncStateMachine)leader.getStateMachine();
      final RaftServer.Division follower = cluster.getFollowers().get(0);
      final AsyncStateMachine followerState = (AsyncStateMachine)follower.getStateMachine();
      final CompletableFuture<Void> applyGate = new CompletableFuture<>();
      try (RaftClient writer = cluster.createClient(leader.getId());
           RaftClient secondWriter = cluster.createClient(leader.getId())) {
        assertReplyExact(0, writer.async().sendReadOnly(QUERY).get(10, TimeUnit.SECONDS));
        assertReplyExact(0, secondWriter.async().sendReadOnly(QUERY).get(10, TimeUnit.SECONDS));
        leaderState.applyGate = applyGate;
        try {
          final CompletableFuture<RaftClientReply> write = writer.async().send(INCREMENT);
          final long writeIndex = leaderState.applyEntered.get(10, TimeUnit.SECONDS);
          assertEquals(writeIndex, leaderState.getLastAppliedTermIndex().getIndex());
          final RaftClientReply noop = secondWriter.async().send(Message.valueOf("NOOP")).get(10, TimeUnit.SECONDS);
          assertTrue(noop.isSuccess());
          final long minIndex = noop.getLogIndex();
          assertTrue(minIndex > writeIndex);
          assertEquals(minIndex, leaderState.getLastAppliedTermIndex().getIndex());
          JavaUtils.attempt(() -> assertEquals(1, followerState.counter.get()),
              100, HUNDRED_MILLIS, "follower applied increment", LOG);
          assertEquals(0, leaderState.counter.get());
          assertFalse(write.isDone());

          final ReadIndexRequestProto request = ReadIndexRequestProto.newBuilder()
              .setServerRequest(ClientProtoUtils.toRaftRpcRequestProtoBuilder(follower.getMemberId(), leader.getId()))
              .setMinIndex(minIndex).setLeaderTerm(leader.getInfo().getCurrentTerm()).build();
          final CompletableFuture<ReadIndexReplyProto> publication =
              RaftServerTestUtil.getServerRpc(follower).async().readIndexAsync(request);
          assertThrows(TimeoutException.class, () -> publication.get(1, TimeUnit.SECONDS),
              "Publishing APPLIED_INDEX must wait for earlier applications, even if a later future completed");
          applyGate.complete(null);
          final ReadIndexReplyProto reply = publication.get(10, TimeUnit.SECONDS);
          assertTrue(reply.getServerReply().getSuccess());
          assertTrue(reply.getReadIndex() >= minIndex);
          assertReplyExact(1, write.get(10, TimeUnit.SECONDS));
        } finally {
          applyGate.complete(null);
        }
      }
    });
  }

  public static class BlockingStateMachine extends CounterStateMachine {
    private final CompletableFuture<Long> applyEntered = new CompletableFuture<>();
    private volatile CompletableFuture<Void> applyGate;

    @Override
    public CompletableFuture<Message> applyTransaction(TransactionContext trx) {
      final CompletableFuture<Void> gate = applyGate;
      if (gate != null) {
        // Pause before either the applied index or the counter changes.
        applyEntered.complete(trx.getLogEntry().getIndex());
        gate.join();
      }
      return super.applyTransaction(trx);
    }
  }

  public static class AsyncStateMachine extends BaseStateMachine {
    private final AtomicInteger counter = new AtomicInteger();
    private final CompletableFuture<Long> applyEntered = new CompletableFuture<>();
    private volatile CompletableFuture<Void> applyGate;

    @Override
    public CompletableFuture<Message> applyTransaction(TransactionContext trx) {
      updateLastAppliedTermIndex(TermIndex.valueOf(trx.getLogEntry()));
      if ("NOOP".equals(trx.getLogEntry().getStateMachineLogEntry().getLogData().toStringUtf8())) {
        return CompletableFuture.completedFuture(Message.valueOf("OK"));
      }
      final CompletableFuture<Void> gate = applyGate;
      if (gate != null) {
        applyEntered.complete(trx.getLogEntry().getIndex());
        return gate.thenApply(ignored -> Message.valueOf(Integer.toString(counter.incrementAndGet())));
      }
      return CompletableFuture.completedFuture(Message.valueOf(Integer.toString(counter.incrementAndGet())));
    }

    @Override
    public CompletableFuture<Message> query(Message request) {
      return CompletableFuture.completedFuture(Message.valueOf(Integer.toString(counter.get())));
    }
  }
}
