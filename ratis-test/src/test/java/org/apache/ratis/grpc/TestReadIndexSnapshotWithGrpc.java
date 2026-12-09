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
import org.apache.ratis.client.RaftClient;
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.protocol.RaftClientReply;
import org.apache.ratis.protocol.RaftPeerId;
import org.apache.ratis.protocol.RaftGroupId;
import org.apache.ratis.proto.RaftProtos.RoleInfoProto;
import org.apache.ratis.server.protocol.TermIndex;
import org.apache.ratis.server.storage.FileInfo;
import org.apache.ratis.server.storage.RaftStorage;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.server.RaftServerConfigKeys.Read.ReadIndex.Type;
import org.apache.ratis.server.impl.ReplyFlusher;
import org.apache.ratis.statemachine.TransactionContext;
import org.apache.ratis.statemachine.impl.BaseStateMachine;
import org.apache.ratis.statemachine.impl.SimpleStateMachineStorage;
import org.apache.ratis.statemachine.impl.SingleFileSnapshotInfo;
import org.apache.ratis.util.MD5FileUtil;
import org.apache.ratis.util.CodeInjectionForTesting;
import org.apache.ratis.util.JavaUtils;
import org.apache.ratis.util.SizeInBytes;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public class TestReadIndexSnapshotWithGrpc extends BaseTest implements MiniRaftClusterWithGrpc.FactoryGet {
  private final RaftProperties properties = new RaftProperties();

  @Override
  public RaftProperties getProperties() {
    return properties;
  }

  private static final AtomicReference<SingleFileSnapshotInfo> SNAPSHOT = new AtomicReference<>();

  @ParameterizedTest
  @CsvSource({"COMMIT_INDEX, true", "COMMIT_INDEX, false", "APPLIED_INDEX, true", "APPLIED_INDEX, false",
      "REPLIED_INDEX, true", "REPLIED_INDEX, false"})
  public void testFollowerThenFollower(Type type, boolean installSnapshotEnabled) throws Exception {
    final RaftProperties p = setStateMachine(SnapshotStateMachine.class);
    RaftServerConfigKeys.Log.setLogMetadataEnabled(p, false);
    RaftServerConfigKeys.Log.Appender.setInstallSnapshotEnabled(p, installSnapshotEnabled);
    RaftServerConfigKeys.Log.setSegmentSizeMax(p, SizeInBytes.valueOf(1024));
    RaftServerConfigKeys.Log.setPurgeGap(p, 1);
    RaftServerConfigKeys.Log.setPurgePreservationLogNum(p, 0);
    RaftServerConfigKeys.Read.setOption(p, RaftServerConfigKeys.Read.Option.LINEARIZABLE);
    RaftServerConfigKeys.Read.setLeaderLeaseEnabled(p, false);
    RaftServerConfigKeys.Read.ReadIndex.setType(p, type);
    runWithNewCluster(3, cluster -> {
      final RaftServer.Division leader = RaftTestUtil.waitForLeader(cluster);
      final SnapshotStateMachine sm = (SnapshotStateMachine)leader.getStateMachine();
      final RaftPeerId f1 = cluster.getFollowers().get(0).getId();
      final RaftServer.Division f2 = cluster.getFollowers().get(1);
      final CompletableFuture<Void> gate = new CompletableFuture<>();
      final CompletableFuture<Void> entered = new CompletableFuture<>();
      final int n = 16;
      try (RaftClient writer = cluster.createClient(leader.getId());
           RaftClient reader = cluster.createClient(f2.getId())) {
        assertEquals("0", reader.async().sendReadOnly(Message.valueOf("GET"), f2.getId())
            .get(10, TimeUnit.SECONDS).getMessage().getContent().toStringUtf8());
        cluster.killServer(f1);
        if (type == Type.REPLIED_INDEX) {
          CodeInjectionForTesting.put(ReplyFlusher.FLUSH, (local, remote, args) -> {
            entered.complete(null);
            gate.join();
            return true;
          });
          entered.get(10, TimeUnit.SECONDS);
        }
        try {
          final List<CompletableFuture<RaftClientReply>> writes = new ArrayList<>();
          for (int i = 0; i < n; i++) {
            writes.add(writer.async().send(Message.valueOf(i + "-" + new String(new char[512]).replace('\0', 'x'))));
          }
          JavaUtils.attempt(() -> assertEquals(n, sm.getCount()),
              100, HUNDRED_MILLIS, "leader applied all entries", LOG);
          final long snapshotIndex = sm.takeSnapshot();
          SNAPSHOT.set(sm.getStateMachineStorage().getLatestSnapshot());
          assertTrue(snapshotIndex >= n);
          leader.getRaftLog().purge(snapshotIndex).get(10, TimeUnit.SECONDS);
          assertTrue(leader.getRaftLog().getStartIndex() > 1, "logs must require snapshot installation");
          if (type == Type.REPLIED_INDEX) {
            assertEquals(0, ((SnapshotStateMachine)f2.getStateMachine()).getCount());
            assertTrue(writes.stream().noneMatch(CompletableFuture::isDone));
          }
          final RaftServer.Division restarted = cluster.restartServer(f1, false);
          JavaUtils.attempt(() -> assertEquals(n,
              ((SnapshotStateMachine)restarted.getStateMachine()).getCount()),
              150, HUNDRED_MILLIS, "follower installed snapshot", LOG);
          assertNotNull(restarted.getStateMachine().getLatestSnapshot());
          assertEquals(snapshotIndex, restarted.getStateMachine().getLatestSnapshot().getIndex());
          JavaUtils.attempt(() -> assertEquals(leader.getId(), restarted.getInfo().getLeaderId()),
              100, HUNDRED_MILLIS, "follower learned leader", LOG);
          final RaftClientReply first = reader.async().sendReadOnly(Message.valueOf("GET"), f1)
              .get(10, TimeUnit.SECONDS);
          assertEquals(Integer.toString(n), first.getMessage().getContent().toStringUtf8());
          final RaftClientReply second = reader.async().sendReadOnly(Message.valueOf("GET"), f2.getId())
              .get(10, TimeUnit.SECONDS);
          assertEquals(Integer.toString(n), second.getMessage().getContent().toStringUtf8());
        } finally {
          gate.complete(null);
          CodeInjectionForTesting.remove(ReplyFlusher.FLUSH);
          SNAPSHOT.set(null);
        }
      }
    });
  }

  public static class SnapshotStateMachine extends BaseStateMachine {
    private final SimpleStateMachineStorage storage = new SimpleStateMachineStorage();
    private int count;

    synchronized int getCount() {
      return count;
    }

    @Override
    public void initialize(RaftServer server, RaftGroupId groupId, RaftStorage raftStorage) throws IOException {
      getLifeCycle().startAndTransition(() -> {
        super.initialize(server, groupId, raftStorage);
        storage.init(raftStorage);
        loadSnapshot();
      });
    }

    private synchronized void loadSnapshot() throws IOException {
      final SingleFileSnapshotInfo snapshot = storage.loadLatestSnapshot();
      if (snapshot != null) {
        updateLastAppliedTermIndex(snapshot.getTermIndex());
        count = Integer.parseInt(new String(Files.readAllBytes(snapshot.getFile().getPath()), StandardCharsets.UTF_8));
      }
    }

    @Override
    public synchronized void reinitialize() throws IOException {
      loadSnapshot();
      super.reinitialize();
    }

    @Override
    public SimpleStateMachineStorage getStateMachineStorage() {
      return storage;
    }

    @Override
    public synchronized CompletableFuture<Message> applyTransaction(TransactionContext trx) {
      updateLastAppliedTermIndex(TermIndex.valueOf(trx.getLogEntry()));
      return CompletableFuture.completedFuture(Message.valueOf(Integer.toString(++count)));
    }

    @Override
    public synchronized CompletableFuture<Message> query(Message request) {
      return CompletableFuture.completedFuture(Message.valueOf(Integer.toString(count)));
    }

    @Override
    public synchronized long takeSnapshot() throws IOException {
      final TermIndex index = getLastAppliedTermIndex();
      if (getLatestSnapshot() != null && getLatestSnapshot().getIndex() == index.getIndex()) {
        return index.getIndex();
      }
      final Path path = storage.getSnapshotFile(index.getTerm(), index.getIndex()).toPath();
      Files.write(path, Integer.toString(count).getBytes(StandardCharsets.UTF_8));
      final FileInfo file = new FileInfo(path, MD5FileUtil.computeAndSaveMd5ForFile(path.toFile()));
      storage.updateLatestSnapshot(new SingleFileSnapshotInfo(file, index));
      return index.getIndex();
    }

    @Override
    public CompletableFuture<TermIndex> notifyInstallSnapshotFromLeader(RoleInfoProto roleInfo, TermIndex first) {
      final SingleFileSnapshotInfo source = SNAPSHOT.get();
      if (source == null) {
        return CompletableFuture.completedFuture(null);
      }
      return CompletableFuture.supplyAsync(() -> {
        try {
          final Path path = storage.getSnapshotFile(source.getTermIndex().getTerm(), source.getIndex()).toPath();
          Files.copy(source.getFile().getPath(), path, StandardCopyOption.REPLACE_EXISTING);
          final FileInfo file = new FileInfo(path, MD5FileUtil.computeAndSaveMd5ForFile(path.toFile()));
          storage.updateLatestSnapshot(new SingleFileSnapshotInfo(file, source.getTermIndex()));
          return source.getTermIndex();
        } catch (IOException e) {
          throw new java.util.concurrent.CompletionException(e);
        }
      });
    }
  }
}
