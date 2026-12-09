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
package org.apache.ratis.server.impl;

import org.apache.ratis.BaseTest;
import org.apache.ratis.RaftTestUtil;
import org.apache.ratis.client.RaftClient;
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.grpc.MiniRaftClusterWithGrpc;
import org.apache.ratis.grpc.TestReadIndexSnapshotWithGrpc.SnapshotStateMachine;
import org.apache.ratis.proto.RaftProtos.InstallSnapshotRequestProto;
import org.apache.ratis.proto.RaftProtos.InstallSnapshotResult;
import org.apache.ratis.proto.RaftProtos.RoleInfoProto;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.protocol.RaftClientReply;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.server.RaftServerConfigKeys.Read.ReadIndex.Type;
import org.apache.ratis.server.leader.LogAppender;
import org.apache.ratis.server.protocol.TermIndex;
import org.apache.ratis.server.storage.FileInfo;
import org.apache.ratis.statemachine.impl.SingleFileSnapshotInfo;
import org.apache.ratis.util.CodeInjectionForTesting;
import org.apache.ratis.util.JavaUtils;
import org.apache.ratis.util.MD5FileUtil;
import org.apache.ratis.util.SizeInBytes;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestReadIndexSnapshotDuringQueryWithGrpc extends BaseTest implements MiniRaftClusterWithGrpc.FactoryGet {
  private static final Message GET = Message.valueOf("GET");
  private static final Message WAIT = Message.valueOf("WAIT");
  private static final AtomicReference<SingleFileSnapshotInfo> SNAPSHOT = new AtomicReference<>();
  private final RaftProperties properties = new RaftProperties();

  @Override
  public RaftProperties getProperties() {
    return properties;
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  public void testSnapshotInstalledDuringQuery(boolean installSnapshotEnabled) throws Exception {
    setStateMachine(BlockingQueryStateMachine.class);
    RaftServerConfigKeys.Log.setLogMetadataEnabled(properties, false);
    RaftServerConfigKeys.Log.Appender.setInstallSnapshotEnabled(properties, installSnapshotEnabled);
    RaftServerConfigKeys.Log.Appender.setSnapshotChunkSizeMax(properties, SizeInBytes.valueOf(1));
    RaftServerConfigKeys.Read.setOption(properties, RaftServerConfigKeys.Read.Option.LINEARIZABLE);
    RaftServerConfigKeys.Read.setLeaderLeaseEnabled(properties, false);
    RaftServerConfigKeys.Read.ReadIndex.setType(properties, Type.REPLIED_INDEX);

    runWithNewCluster(3, cluster -> {
      final RaftServerImpl leader = (RaftServerImpl)RaftTestUtil.waitForLeader(cluster);
      final BlockingQueryStateMachine leaderState = (BlockingQueryStateMachine)leader.getStateMachine();
      final RaftServerImpl first = (RaftServerImpl)cluster.getFollowers().get(0);
      final BlockingQueryStateMachine firstState = (BlockingQueryStateMachine)first.getStateMachine();
      final RaftServer.Division second = cluster.getFollowers().get(1);
      final CompletableFuture<Void> flushGate = new CompletableFuture<>();
      final CompletableFuture<Void> flushEntered = new CompletableFuture<>();
      try (RaftClient writer = cluster.createClient(leader.getId())) {
        assertEquals("0", first.readOnlyAsync(GET).get(10, TimeUnit.SECONDS).getContent().toStringUtf8());
        assertEquals("0", second.readOnlyAsync(GET).get(10, TimeUnit.SECONDS).getContent().toStringUtf8());
        final CompletableFuture<Message> read = first.readOnlyAsync(WAIT);
        firstState.queryEntered.get(10, TimeUnit.SECONDS);
        CodeInjectionForTesting.put(ReplyFlusher.FLUSH, (local, remote, args) -> {
          flushEntered.complete(null);
          flushGate.join();
          return true;
        });
        try {
          flushEntered.get(10, TimeUnit.SECONDS);
          final CompletableFuture<RaftClientReply> write = writer.async().send(Message.valueOf("INCREMENT"));
          JavaUtils.attempt(() -> assertEquals("1", leaderState.query(GET).join().getContent().toStringUtf8()),
              100, HUNDRED_MILLIS, "leader applied increment", LOG);
          assertEquals("0", firstState.query(GET).join().getContent().toStringUtf8());
          assertEquals(0, first.getRaftLog().getLastCommittedIndex());
          assertFalse(read.isDone());
          assertFalse(write.isDone());

          final long snapshotIndex = leaderState.takeSnapshot();
          final SingleFileSnapshotInfo snapshot = leaderState.getStateMachineStorage().getLatestSnapshot();
          assertNotNull(snapshot);
          assertTrue(snapshotIndex > first.getRaftLog().getLastCommittedIndex());
          SNAPSHOT.set(snapshot);
          final LogAppender appender = leader.getRole().getLeaderState().orElseThrow(AssertionError::new)
              .getLogAppender(first.getId()).orElseThrow(AssertionError::new);
          if (installSnapshotEnabled) {
            for (InstallSnapshotRequestProto request : appender.newInstallSnapshotRequests(
                UUID.randomUUID().toString(), snapshot)) {
              assertEquals(InstallSnapshotResult.SUCCESS, first.installSnapshot(request).getResult());
            }
          } else {
            final InstallSnapshotRequestProto request = appender.newInstallSnapshotNotificationRequest(
                TermIndex.valueOf(snapshot.getTermIndex().getTerm(), snapshotIndex + 1));
            JavaUtils.attempt(() -> assertEquals(InstallSnapshotResult.SNAPSHOT_INSTALLED,
                first.installSnapshot(request).getResult()),
                100, HUNDRED_MILLIS, "state machine installed snapshot", LOG);
          }
          JavaUtils.attempt(() -> assertEquals("1", firstState.query(GET).join().getContent().toStringUtf8()),
              100, HUNDRED_MILLIS, "follower restored snapshot", LOG);
          JavaUtils.attempt(() -> assertEquals(snapshotIndex, first.getState().getLastAppliedIndex()),
              100, HUNDRED_MILLIS, "follower completed snapshot reload", LOG);
          assertEquals(snapshotIndex, firstState.getLatestSnapshot().getIndex());
          assertFalse(read.isDone(), "The original query must still be waiting after snapshot installation");

          firstState.queryGate.complete(null);
          assertEquals("1", read.get(10, TimeUnit.SECONDS).getContent().toStringUtf8());
          assertFalse(flushGate.isDone());
          assertFalse(write.isDone());
          assertEquals("1", second.readOnlyAsync(GET).get(10, TimeUnit.SECONDS).getContent().toStringUtf8());
          assertFalse(flushGate.isDone(), "Publishing the first read must advance the second follower");
          assertFalse(write.isDone());
        } finally {
          firstState.queryGate.complete(null);
          flushGate.complete(null);
          CodeInjectionForTesting.remove(ReplyFlusher.FLUSH);
          SNAPSHOT.set(null);
        }
      }
    });
  }

  public static class BlockingQueryStateMachine extends SnapshotStateMachine {
    private final CompletableFuture<Void> queryEntered = new CompletableFuture<>();
    private final CompletableFuture<Void> queryGate = new CompletableFuture<>();

    @Override
    public CompletableFuture<Message> query(Message request) {
      if (WAIT.getContent().equals(request.getContent())) {
        queryEntered.complete(null);
        return queryGate.thenCompose(ignored -> super.query(GET));
      }
      return super.query(request);
    }

    @Override
    public CompletableFuture<TermIndex> notifyInstallSnapshotFromLeader(RoleInfoProto roleInfo, TermIndex first) {
      final SingleFileSnapshotInfo source = SNAPSHOT.get();
      if (source == null) {
        return CompletableFuture.completedFuture(null);
      }
      return CompletableFuture.supplyAsync(() -> {
        try {
          final Path path = getStateMachineStorage().getSnapshotFile(
              source.getTermIndex().getTerm(), source.getIndex()).toPath();
          Files.copy(source.getFile().getPath(), path, StandardCopyOption.REPLACE_EXISTING);
          final FileInfo file = new FileInfo(path, MD5FileUtil.computeAndSaveMd5ForFile(path.toFile()));
          getStateMachineStorage().updateLatestSnapshot(new SingleFileSnapshotInfo(file, source.getTermIndex()));
          return source.getTermIndex();
        } catch (IOException e) {
          throw new CompletionException(e);
        }
      });
    }
  }
}
