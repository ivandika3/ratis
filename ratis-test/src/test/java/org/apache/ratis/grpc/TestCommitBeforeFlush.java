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
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.proto.RaftProtos.CommitInfoProto;
import org.apache.ratis.proto.RaftProtos.ReplicationLevel;
import org.apache.ratis.protocol.ClientId;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.protocol.RaftClientReply;
import org.apache.ratis.protocol.RaftClientRequest;
import org.apache.ratis.protocol.RaftPeer;
import org.apache.ratis.protocol.SetConfigurationRequest;
import org.apache.ratis.protocol.exceptions.ResourceUnavailableException;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.server.impl.MiniRaftCluster;
import org.apache.ratis.statemachine.StateMachine;
import org.apache.ratis.statemachine.impl.BaseStateMachine;
import org.apache.ratis.util.JavaUtils;
import org.apache.ratis.util.TimeDuration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

@Timeout(30)
public class TestCommitBeforeFlush extends BaseTest {
  public static class DelayedFlush extends BaseStateMachine {
    private volatile CompletableFuture<Void> flush = CompletableFuture.completedFuture(null);

    @Override
    public CompletableFuture<Void> flush(long index) {
      return flush;
    }
  }

  private static CompletableFuture<RaftClientReply> send(RaftServer.Division leader, long callId,
      RaftClientRequest.Type type) throws Exception {
    return leader.getRaftServer().submitClientRequestAsync(RaftClientRequest.newBuilder()
        .setClientId(ClientId.randomId()).setGroupId(leader.getMemberId().getGroupId())
        .setLeaderId(leader.getId()).setCallId(callId).setType(type).setMessage(Message.valueOf("write")).build());
  }

  private static RaftProperties newProperties() {
    final RaftProperties properties = new RaftProperties();
    RaftServerConfigKeys.Rpc.setTimeoutMin(properties, TimeDuration.valueOf(500, TimeUnit.MILLISECONDS));
    RaftServerConfigKeys.Rpc.setTimeoutMax(properties, TimeDuration.ONE_SECOND);
    properties.setClass(MiniRaftCluster.STATEMACHINE_CLASS_KEY, DelayedFlush.class, StateMachine.class);
    RaftServerConfigKeys.Log.setCommitBeforeFlushEnabled(properties, true);
    RaftServerConfigKeys.Write.setElementLimit(properties, 1);
    RaftServerConfigKeys.Log.setLogMetadataEnabled(properties, false);
    return properties;
  }

  @Test
  public void testInMemoryCopiesDoNotFormAQuorum() throws Exception {
    try (MiniRaftCluster cluster = MiniRaftClusterWithGrpc.FACTORY.newCluster(3, newProperties())) {
      cluster.start();
      final RaftServer.Division leader = RaftTestUtil.waitForLeader(cluster);
      final List<RaftServer.Division> followers = cluster.getFollowers();
      final long index = leader.getRaftLog().getNextIndex();
      final CompletableFuture<Void> flush = new CompletableFuture<>();
      followers.forEach(f -> ((DelayedFlush) f.getStateMachine()).flush = flush);
      final CompletableFuture<RaftClientReply> write;
      try {
        write = send(leader, 1, RaftClientRequest.writeRequestType());
        JavaUtils.attempt(() -> {
          Assertions.assertEquals(index, leader.getRaftLog().getFlushIndex());
          for (RaftServer.Division follower : followers) {
            Assertions.assertTrue(follower.getRaftLog().getNextIndex() > index);
            Assertions.assertTrue(follower.getRaftLog().getFlushIndex() < index);
          }
        }, 100, TimeDuration.valueOf(50, TimeUnit.MILLISECONDS), "append to both followers", LOG);
        Assertions.assertTrue(leader.getRaftLog().getLastCommittedIndex() < index);
        Assertions.assertFalse(write.isDone());
      } finally {
        flush.complete(null);
      }
      Assertions.assertTrue(write.get(5, TimeUnit.SECONDS).isSuccess());
    }
  }

  @Test
  public void testFollowerCommitDoesNotAcknowledgePendingAppend() throws Exception {
    final RaftProperties properties = newProperties();
    GrpcConfigKeys.Server.setHeartbeatChannel(properties, true);
    RaftServerConfigKeys.Log.setAsyncFlushEnabled(properties, true);
    RaftServerConfigKeys.Log.StateMachineData.setSync(properties, false);
    try (MiniRaftCluster cluster = MiniRaftClusterWithGrpc.FACTORY.newCluster(3, properties)) {
      cluster.start();
      final RaftServer.Division leader = RaftTestUtil.waitForLeader(cluster);
      final RaftServer.Division follower = cluster.getFollowers().get(0);
      final DelayedFlush sm = (DelayedFlush) follower.getStateMachine();
      sm.flush = new CompletableFuture<>();
      final CompletableFuture<RaftClientReply> all;
      final CompletableFuture<RaftClientReply> allCommitted;
      try {
        final RaftClientReply write = send(leader, 1, RaftClientRequest.writeRequestType()).get(5, TimeUnit.SECONDS);
        Assertions.assertTrue(write.isSuccess(), write::toString);
        final long index = write.getLogIndex();
        all = send(leader, 2, RaftClientRequest.watchRequestType(index, ReplicationLevel.ALL));
        allCommitted = send(leader, 3, RaftClientRequest.watchRequestType(index, ReplicationLevel.ALL_COMMITTED));
        JavaUtils.attempt(() -> {
          Assertions.assertEquals(index, follower.getInfo().getLastAppliedIndex());
          final CommitInfoProto info = leader.getCommitInfos().stream()
              .filter(i -> i.getServer().getId().equals(follower.getId().toByteString())).findFirst().get();
          Assertions.assertEquals(index, info.getCommitIndex());
          Assertions.assertTrue(info.getPersistedIndex() < index);
        }, 100, TimeDuration.valueOf(50, TimeUnit.MILLISECONDS), "follower commit before flush", LOG);
        Assertions.assertTrue(follower.getRaftLog().getFlushIndex() < index);
        Assertions.assertFalse(all.isDone());
        Assertions.assertFalse(allCommitted.isDone());
      } finally {
        sm.flush.complete(null);
      }
      Assertions.assertTrue(all.get(5, TimeUnit.SECONDS).isSuccess());
      Assertions.assertTrue(allCommitted.get(5, TimeUnit.SECONDS).isSuccess());
    }
  }

  @Test
  public void testConfigurationWaitsForLeaderFlush() throws Exception {
    try (MiniRaftCluster cluster = MiniRaftClusterWithGrpc.FACTORY.newCluster(3, newProperties())) {
      cluster.start();
      final RaftServer.Division leader = RaftTestUtil.waitForLeader(cluster);
      // Keep three voters in both configurations so the followers alone form a quorum.
      final List<RaftPeer> peers = new ArrayList<>();
      peers.add(RaftPeer.newBuilder(leader.getPeer()).setPriority(1).build());
      cluster.getFollowers().forEach(f -> peers.add(f.getPeer()));
      final long index = leader.getRaftLog().getNextIndex();
      final DelayedFlush sm = (DelayedFlush) leader.getStateMachine();
      sm.flush = new CompletableFuture<>();
      final CompletableFuture<RaftClientReply> change;
      try {
        change = leader.getRaftServer().setConfigurationAsync(new SetConfigurationRequest(ClientId.randomId(),
            leader.getId(), leader.getMemberId().getGroupId(), 1, peers));
        JavaUtils.attempt(() -> {
          final long persisted = leader.getCommitInfos().stream().filter(i -> i.getPersistedIndex() >= index).count();
          Assertions.assertEquals(2, persisted);
        }, 100, TimeDuration.valueOf(50, TimeUnit.MILLISECONDS), "replicate configuration", LOG);
        Assertions.assertTrue(leader.getRaftLog().get(index).hasConfigurationEntry());
        Assertions.assertTrue(leader.getRaftLog().getLastCommittedIndex() < index);
        Assertions.assertFalse(change.isDone());
      } finally {
        sm.flush.complete(null);
      }
      Assertions.assertTrue(change.get(5, TimeUnit.SECONDS).isSuccess());
    }
  }

  @Test
  public void testLeaderWaitsForLocalFlushOnlyForAllAndWritePermits() throws Exception {
    try (MiniRaftCluster cluster = MiniRaftClusterWithGrpc.FACTORY.newCluster(3, newProperties())) {
      cluster.start();
      final RaftServer.Division leader = RaftTestUtil.waitForLeader(cluster);
      final DelayedFlush sm = (DelayedFlush) leader.getStateMachine();
      sm.flush = new CompletableFuture<>();
      final CompletableFuture<RaftClientReply> all;
      final CompletableFuture<RaftClientReply> allCommitted;
      try {
        final RaftClientReply write = send(leader, 1, RaftClientRequest.writeRequestType()).get(5, TimeUnit.SECONDS);
        Assertions.assertTrue(write.isSuccess(), write::toString);
        final long index = write.getLogIndex();
        Assertions.assertEquals(index, leader.getRaftLog().getLastCommittedIndex());
        Assertions.assertTrue(leader.getRaftLog().getFlushIndex() < index);
        final CommitInfoProto local = write.getCommitInfos().stream()
            .filter(i -> i.getServer().getId().equals(leader.getId().toByteString())).findFirst().get();
        Assertions.assertEquals(index, local.getCommitIndex());
        Assertions.assertTrue(local.hasPersistedIndex());
        Assertions.assertTrue(local.getPersistedIndex() < index);
        all = send(leader, 2, RaftClientRequest.watchRequestType(index, ReplicationLevel.ALL));
        allCommitted = send(leader, 3, RaftClientRequest.watchRequestType(index, ReplicationLevel.ALL_COMMITTED));
        final RaftClientReply majority = send(leader, 4,
            RaftClientRequest.watchRequestType(index, ReplicationLevel.MAJORITY_COMMITTED)).get(5, TimeUnit.SECONDS);
        Assertions.assertTrue(majority.isSuccess(), majority::toString);
        Assertions.assertFalse(all.isDone());
        Assertions.assertFalse(allCommitted.isDone());
        final ExecutionException failure = Assertions.assertThrows(ExecutionException.class,
            () -> send(leader, 5, RaftClientRequest.writeRequestType()).get(5, TimeUnit.SECONDS));
        Assertions.assertInstanceOf(ResourceUnavailableException.class, failure.getCause());
      } finally {
        sm.flush.complete(null);
      }
      Assertions.assertTrue(all.get(5, TimeUnit.SECONDS).isSuccess());
      Assertions.assertTrue(allCommitted.get(5, TimeUnit.SECONDS).isSuccess());
      Assertions.assertTrue(send(leader, 6, RaftClientRequest.writeRequestType()).get(5, TimeUnit.SECONDS).isSuccess());
    }
  }
}
