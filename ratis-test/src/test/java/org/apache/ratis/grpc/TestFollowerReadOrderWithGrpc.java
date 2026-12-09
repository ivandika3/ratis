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
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.protocol.RaftClientReply;
import org.apache.ratis.protocol.RaftPeerId;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.server.RaftServerConfigKeys.Read.ReadIndex.Type;
import org.apache.ratis.statemachine.TransactionContext;
import org.apache.ratis.util.JavaUtils;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.apache.ratis.ReadOnlyRequestTests.INCREMENT;
import static org.apache.ratis.ReadOnlyRequestTests.QUERY;
import static org.apache.ratis.ReadOnlyRequestTests.assertReplyExact;
import static org.apache.ratis.server.RaftServerConfigKeys.Read.Option.LINEARIZABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestFollowerReadOrderWithGrpc extends BaseTest implements MiniRaftClusterWithGrpc.FactoryGet {
  @ParameterizedTest(name = "{0}, sameClient={1}")
  @CsvSource({"COMMIT_INDEX, false", "COMMIT_INDEX, true", "APPLIED_INDEX, false", "APPLIED_INDEX, true",
      "REPLIED_INDEX, false", "REPLIED_INDEX, true"})
  public void testFollowerReadBeforeLeaderRead(Type readIndexType, boolean sameClient) throws Exception {
    final RaftProperties properties = setStateMachine(BlockingStateMachine.class);
    RaftServerConfigKeys.Read.setOption(properties, LINEARIZABLE);
    RaftServerConfigKeys.Read.setLeaderLeaseEnabled(properties, false);
    RaftServerConfigKeys.Read.ReadIndex.setType(properties, readIndexType);
    RaftServerConfigKeys.Log.setLogMetadataEnabled(properties, true);
    RaftClientConfigKeys.Async.Experimental.setSendDummyRequest(properties, true);
    try {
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
            if (readIndexType != Type.COMMIT_INDEX) {
              assertTrue(follower.getRaftLog().getLastCommittedIndex() < writeIndex,
                  "AppendEntries must still advertise the lower read index before recovery");
            }

            // Recovery uses the persisted metadata, even if AppendEntries advertised a lower commit index.
            final RaftServer.Division restarted = cluster.restartServer(followerId, false);
            final CounterStateMachine followerStateMachine = (CounterStateMachine)restarted.getStateMachine();
            JavaUtils.attempt(() -> assertEquals(1, followerStateMachine.getCount()),
                100, HUNDRED_MILLIS, "restarted follower applied the recovered commit index", LOG);
            assertEquals(leader.getId(), RaftTestUtil.waitForLeader(cluster).getId());
            JavaUtils.attempt(() -> assertEquals(leader.getId(), restarted.getInfo().getLeaderId()),
                100, HUNDRED_MILLIS, "restarted follower learned the leader", LOG);

            final RaftClient reader = sameClient ? leaderReader : followerReader;
            final CompletableFuture<RaftClientReply> followerRead = reader.async().sendReadOnly(QUERY, followerId);
            if (readIndexType == Type.APPLIED_INDEX) {
              org.junit.jupiter.api.Assertions.assertThrows(TimeoutException.class,
                  () -> followerRead.get(1, TimeUnit.SECONDS));
              applyGate.complete(null);
            }
            assertReplyExact(1, followerRead.get(10, TimeUnit.SECONDS));
            if (readIndexType != Type.APPLIED_INDEX) {
              assertEquals(0, stateMachine.getCount());
              assertFalse(write.isDone(), "The follower read must finish while leader application is blocked");
            }

            final CompletableFuture<RaftClientReply> read =
                leaderReader.async().sendReadOnly(QUERY, leader.getId());
            try {
              assertReplyExact(1, read.get(1, TimeUnit.SECONDS));
            } catch (TimeoutException ignored) {
              // A safe read may wait for the leader to apply the increment.
            }
            applyGate.complete(null);
            assertReplyExact(1, read.get(10, TimeUnit.SECONDS));
            assertReplyExact(1, write.get(10, TimeUnit.SECONDS));
          } finally {
            applyGate.complete(null);
          }
        }
      });
    } finally {
      setStateMachine(CounterStateMachine.class);
    }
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
}
