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
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.proto.RaftProtos.AppendEntriesReplyProto;
import org.apache.ratis.proto.RaftProtos.AppendEntriesReplyProto.AppendResult;
import org.apache.ratis.proto.RaftProtos.AppendEntriesRequestProto;
import org.apache.ratis.proto.RaftProtos.LogEntryProto;
import org.apache.ratis.proto.RaftProtos.RaftGroupIdProto;
import org.apache.ratis.proto.RaftProtos.RaftRpcRequestProto;
import org.apache.ratis.proto.RaftProtos.RaftPeerRole;
import org.apache.ratis.proto.RaftProtos.StateMachineEntryProto;
import org.apache.ratis.proto.RaftProtos.StateMachineLogEntryProto;
import org.apache.ratis.protocol.ClientId;
import org.apache.ratis.protocol.RaftGroup;
import org.apache.ratis.protocol.RaftGroupId;
import org.apache.ratis.protocol.RaftGroupMemberId;
import org.apache.ratis.protocol.RaftPeer;
import org.apache.ratis.protocol.RaftPeerId;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.server.RaftServerRpc;
import org.apache.ratis.server.protocol.TermIndex;
import org.apache.ratis.server.protocol.RaftServerProtocol.Op;
import org.apache.ratis.server.raftlog.LogProtoUtils;
import org.apache.ratis.server.raftlog.RaftLog;
import org.apache.ratis.server.storage.RaftStorage;
import org.apache.ratis.statemachine.TransactionContext;
import org.apache.ratis.statemachine.impl.BaseStateMachine;
import org.apache.ratis.thirdparty.com.google.protobuf.ByteString;
import org.apache.ratis.util.CodeInjectionForTesting;
import org.apache.ratis.util.FileUtils;
import org.apache.ratis.util.JavaUtils;
import org.apache.ratis.util.TimeDuration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * RATIS-2644 and RATIS-2847: delayed appends must not overwrite newer committed
 * entries or acknowledge entries that were never appended, and must reply
 * NOT_LEADER with the current term after a higher-term vote.
 */
public class TestStaleAppendEntriesReply extends BaseTest {
  private static final RaftPeerId LEADER = RaftPeerId.valueOf("s1");
  private static final RaftPeerId FOLLOWER = RaftPeerId.valueOf("s2");
  private static final RaftPeerId CANDIDATE = RaftPeerId.valueOf("s3");

  @Test
  @Timeout(60)
  public void appendEntriesRepliesNotLeaderAfterHigherTermVote() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File storageVolume = new File(getTestDir(), "storage");
    FileUtils.deleteFully(storageVolume);

    try (RaftServerImpl follower = newServer(group, storageVolume)) {
      follower.start();
      final long oldTerm = 1L;
      // Move the follower to term 1 under LEADER and confirm a normal append succeeds.
      Assertions.assertEquals(AppendResult.SUCCESS,
          follower.appendEntries(appendEntries(group, oldTerm, 0, 0)).getResult());
      JavaUtils.attempt(() -> Assertions.assertEquals(0, follower.getState().getLastAppliedIndex()),
          100, HUNDRED_MILLIS, "initial append applied", LOG);

      // Hold the next (old-leader) append right before it reaches the RaftLog.
      final AppendBlocker blocker = new AppendBlocker();
      CodeInjectionForTesting.put(RaftServerImpl.APPEND_ENTRIES_BEFORE_APPEND_LOG, blocker);
      final CompletableFuture<AppendEntriesReplyProto> replyFuture;
      try {
        replyFuture = follower.appendEntriesAsync(appendEntries(group, oldTerm, 1, 1, TermIndex.valueOf(oldTerm, 0)));
        Assertions.assertTrue(blocker.awaitBlocked(10, TimeUnit.SECONDS),
            "follower did not reach the accepted-before-append window");

        // The follower moves to a higher term before the append completes, as it would
        // after granting a higher-term vote. (A direct requestVote is rejected here because
        // the follower's leader-lease still considers LEADER valid within the RPC timeout.)
        follower.changeToFollowerAndPersistMetadata(oldTerm + 1, true, Op.REQUEST_VOTE).join();
        Assertions.assertEquals(oldTerm + 1, follower.getState().getCurrentTerm());
      } finally {
        blocker.release();
        CodeInjectionForTesting.remove(RaftServerImpl.APPEND_ENTRIES_BEFORE_APPEND_LOG);
      }

      // The in-flight append completes after the vote: it must reply NOT_LEADER
      // with the current (higher) term, not a stale SUCCESS.
      final AppendEntriesReplyProto reply = replyFuture.get(10, TimeUnit.SECONDS);
      Assertions.assertEquals(AppendResult.NOT_LEADER, reply.getResult(),
          "expected NOT_LEADER after the term advanced, got: " + reply.getResult());
      Assertions.assertEquals(oldTerm + 1, reply.getTerm(),
          "the reply must carry the follower's current term so the old leader steps down");
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  public void delayedAppendCannotReplaceHigherTermCommittedEntries(boolean compose) throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "delayed-append-" + compose);
    FileUtils.deleteFully(volume);
    try (MetadataGateServer follower = newServer(group, volume, compose)) {
      follower.start();
      Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(appendEntries(group, 1, 0, 0)).getResult());
      follower.holdNextAppend.set(true);
      final AppendEntriesRequestProto oldRequest = appendEntries(group, 1, 1, 1, TermIndex.valueOf(1, 0))
          .toBuilder().addEntries(LogProtoUtils.toLogEntryProto(0, 1, 2)).build();
      final CompletableFuture<AppendEntriesReplyProto> oldReply = CompletableFuture.supplyAsync(() -> {
        try {
          return follower.appendEntries(oldRequest);
        } catch (IOException e) {
          throw new CompletionException(e);
        }
      });
      try {
        Assertions.assertTrue(follower.accepted.await(10, TimeUnit.SECONDS), "Old append was not accepted");
        final AppendEntriesRequestProto replacement = appendEntries(group, 2, 2, 1, TermIndex.valueOf(1, 0))
            .toBuilder().setLeaderCommit(1).build();
        Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(replacement).getResult());
        JavaUtils.attempt(() -> Assertions.assertEquals(1, follower.getState().getLastAppliedIndex()),
            100, HUNDRED_MILLIS, "higher-term entry applied", LOG);
        follower.resume.complete(null);
        final AppendEntriesReplyProto rejected = oldReply.get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(AppendResult.NOT_LEADER, rejected.getResult());
        Assertions.assertEquals(2, rejected.getTerm(), "The rejected append must carry the current term");
        Assertions.assertEquals(1, follower.getRaftLog().getLastCommittedIndex());
        Assertions.assertEquals(2, follower.getRaftLog().get(1).getTerm(),
            "Delayed lower-term append replaced a committed higher-term entry");
        Assertions.assertEquals(2, follower.getRaftLog().getNextIndex(),
            "Delayed lower-term append resurrected its uncommitted suffix");
      } finally {
        follower.resume.complete(null);
        oldReply.handle((reply, failure) -> null).get(10, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  @Timeout(30)
  public void higherTermAppendCannotAcknowledgeAnOlderComposedAppend() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "composed-append");
    FileUtils.deleteFully(volume);
    try (MetadataGateServer follower = newServer(group, volume, true)) {
      follower.start();
      Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(appendEntries(group, 1, 0, 0)).getResult());
      final AppendBlocker blocker = new AppendBlocker();
      CodeInjectionForTesting.put(RaftServerImpl.APPEND_ENTRIES_BEFORE_APPEND_LOG, blocker);
      try {
        final CompletableFuture<AppendEntriesReplyProto> oldReply = follower.appendEntriesAsync(
            appendEntries(group, 1, 1, 1, TermIndex.valueOf(1, 0)));
        Assertions.assertTrue(blocker.awaitBlocked(10, TimeUnit.SECONDS));
        final AppendEntriesRequestProto replacement = appendEntries(group, 2, 2, 1, TermIndex.valueOf(1, 0))
            .toBuilder().setLeaderCommit(1).build();
        final CompletableFuture<AppendEntriesReplyProto> replacementReply = follower.appendEntriesAsync(replacement);
        Assertions.assertEquals(2, follower.getState().getCurrentTerm());
        blocker.release();
        Assertions.assertEquals(AppendResult.NOT_LEADER, oldReply.get(10, TimeUnit.SECONDS).getResult());
        Assertions.assertEquals(AppendResult.SUCCESS, replacementReply.get(10, TimeUnit.SECONDS).getResult());
        Assertions.assertTrue(follower.getRaftLog().getFlushIndex() >= 1,
            "The higher-term request must persist its own entry before acknowledging success");
        Assertions.assertEquals(2, follower.getRaftLog().get(1).getTerm());
      } finally {
        blocker.release();
        CodeInjectionForTesting.remove(RaftServerImpl.APPEND_ENTRIES_BEFORE_APPEND_LOG);
      }
    }
  }

  @Test
  @Timeout(30)
  public void pausedAppendDoesNotPreventReplicationAfterResume() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "paused-append");
    FileUtils.deleteFully(volume);
    try (MetadataGateServer follower = newServer(group, volume, true)) {
      follower.start();
      Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(appendEntries(group, 1, 0, 0)).getResult());
      final AppendBlocker blocker = new AppendBlocker();
      CodeInjectionForTesting.put(RaftServerImpl.APPEND_ENTRIES_BEFORE_APPEND_LOG, blocker);
      try {
        final AppendEntriesRequestProto request = appendEntries(group, 1, 1, 1, TermIndex.valueOf(1, 0));
        final CompletableFuture<AppendEntriesReplyProto> reply = follower.appendEntriesAsync(request);
        Assertions.assertTrue(blocker.awaitBlocked(10, TimeUnit.SECONDS));
        Assertions.assertTrue(follower.pause());
        blocker.release();
        Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
            () -> reply.get(10, TimeUnit.SECONDS));
        Assertions.assertTrue(follower.resume());
        Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(request).getResult(),
            "A transient pause must not fail the composed append chain permanently");
      } finally {
        blocker.release();
        CodeInjectionForTesting.remove(RaftServerImpl.APPEND_ENTRIES_BEFORE_APPEND_LOG);
      }
    }
  }

  @Test
  @Timeout(30)
  public void duplicateAppendWaitsForOriginalPersistence() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "duplicate-append-persistence");
    FileUtils.deleteFully(volume);
    final DiskBlocker blocker = new DiskBlocker();
    final String injection = "SegmentedRaftLogWorker.runWorker";
    CodeInjectionForTesting.put(injection, blocker);
    try (MetadataGateServer follower = newServer(group, volume)) {
      try {
        follower.start();
        Assertions.assertTrue(blocker.blocked.await(10, TimeUnit.SECONDS), "Disk worker did not start");
        final RaftLog log = follower.getRaftLog();
        final List<LogEntryProto> entries = Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 0));
        final CompletableFuture<Void> original = JavaUtils.allOf(log.append(entries));
        Assertions.assertTrue(log.contains(TermIndex.valueOf(1, 0)), "Accepted entries must be visible before flush");
        Assertions.assertFalse(original.isDone(), "The blocked disk worker must prevent persistence");
        final CompletableFuture<Void> duplicate = JavaUtils.allOf(log.append(entries));
        Assertions.assertFalse(duplicate.isDone(), "A duplicate must wait for the original entries to become durable");
        blocker.release.countDown();
        original.get(10, TimeUnit.SECONDS);
        duplicate.get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(0, log.getFlushIndex());
      } finally {
        blocker.release.countDown();
      }
    } finally {
      blocker.release.countDown();
      CodeInjectionForTesting.remove(injection);
    }
  }

  @Test
  @Timeout(30)
  public void logAppendCannotReplaceCommittedEntries() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "committed-log-append");
    FileUtils.deleteFully(volume);
    try (MetadataGateServer follower = newServer(group, volume)) {
      follower.start();
      final RaftLog log = follower.getRaftLog();
      JavaUtils.allOf(log.append(Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 2, 0))))
          .get(10, TimeUnit.SECONDS);
      Assertions.assertTrue(log.updateCommitIndex(0, 2, false));
      Assertions.assertThrows(IllegalStateException.class,
          () -> log.append(Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 0))),
          "Log conflict resolution must reject replacing a committed entry before truncating it");
      Assertions.assertEquals(2, log.get(0).getTerm());
      Assertions.assertEquals(0, log.getLastCommittedIndex());
      Assertions.assertEquals(1, log.getNextIndex());
    }
  }

  @Test
  @Timeout(30)
  public void overlappingAppendMustPersistItsAdditionalEntries() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "overlapping-append");
    FileUtils.deleteFully(volume);
    try (MetadataGateServer follower = newServer(group, volume, true)) {
      follower.start();
      Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(appendEntries(group, 1, 0, 0)).getResult());
      final AppendBlocker blocker = new AppendBlocker();
      CodeInjectionForTesting.put(RaftServerImpl.APPEND_ENTRIES_BEFORE_APPEND_LOG, blocker);
      final CompletableFuture<AppendEntriesReplyProto> first = CompletableFuture.supplyAsync(() -> {
        try {
          return follower.appendEntries(appendEntries(group, 1, 1, 1, TermIndex.valueOf(1, 0)));
        } catch (IOException e) {
          throw new CompletionException(e);
        }
      });
      try {
        Assertions.assertTrue(blocker.awaitBlocked(10, TimeUnit.SECONDS));
        final AppendEntriesRequestProto extended = appendEntries(group, 1, 2, 1, TermIndex.valueOf(1, 0))
            .toBuilder().addEntries(LogProtoUtils.toLogEntryProto(0, 1, 2)).build();
        final CompletableFuture<AppendEntriesReplyProto> second = follower.appendEntriesAsync(extended);
        blocker.release();
        Assertions.assertEquals(AppendResult.SUCCESS, first.get(10, TimeUnit.SECONDS).getResult());
        Assertions.assertEquals(AppendResult.SUCCESS, second.get(10, TimeUnit.SECONDS).getResult(),
            "Sharing a starting index must not discard the request's additional entries");
        Assertions.assertTrue(follower.getRaftLog().contains(TermIndex.valueOf(1, 2)));
        Assertions.assertTrue(follower.getRaftLog().getFlushIndex() >= 2);
      } finally {
        blocker.release();
        CodeInjectionForTesting.remove(RaftServerImpl.APPEND_ENTRIES_BEFORE_APPEND_LOG);
        first.handle((reply, failure) -> null).get(10, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  @Timeout(30)
  public void appendSubmissionWaitsOutsideTheLogMutation() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "append-submission-capacity");
    FileUtils.deleteFully(volume);
    final DiskBlocker blocker = new DiskBlocker();
    final String injection = "SegmentedRaftLogWorker.runWorker";
    CodeInjectionForTesting.put(injection, blocker);
    try (MetadataGateServer follower = newServer(group, volume, true,
        properties -> RaftServerConfigKeys.Log.setQueueElementLimit(properties, 1))) {
      try {
        follower.start();
        Assertions.assertTrue(blocker.blocked.await(10, TimeUnit.SECONDS));
        final RaftLog log = follower.getRaftLog();
        final List<LogEntryProto> entries = Arrays.asList(LogProtoUtils.toLogEntryProto(0, 1, 0),
            LogProtoUtils.toLogEntryProto(0, 1, 1), LogProtoUtils.toLogEntryProto(0, 1, 2));
        final RaftLog.AppendResult accepted = CompletableFuture.supplyAsync(() -> tryAppend(log, entries))
            .get(5, TimeUnit.SECONDS);
        Assertions.assertTrue(accepted.isAccepted(), "Accepting a batch must not wait for the blocked disk queue");
        final CompletableFuture<Void> persisted = JavaUtils.allOf(accepted.getFutures());
        Assertions.assertFalse(persisted.isDone());
        for (int index = 0; index < 3; index++) {
          Assertions.assertTrue(log.contains(TermIndex.valueOf(1, index)));
        }
        final List<LogEntryProto> following = Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 3));
        final RaftLog.AppendResult retry = tryAppend(log, following);
        Assertions.assertFalse(retry.isAccepted(), "Only one batch may wait for disk submission capacity");
        Assertions.assertFalse(retry.getAvailableFuture().isDone());
        Assertions.assertEquals(3, log.getNextIndex(), "A retry result must not change the log");
        blocker.release.countDown();
        retry.getAvailableFuture().get(10, TimeUnit.SECONDS);
        final RaftLog.AppendResult next = tryAppend(log, following);
        Assertions.assertTrue(next.isAccepted());
        persisted.get(10, TimeUnit.SECONDS);
        JavaUtils.allOf(next.getFutures()).get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(3, log.getFlushIndex());
        for (int index = 0; index < 4; index++) {
          Assertions.assertEquals(TermIndex.valueOf(1, index), log.getTermIndex(index));
        }
      } finally {
        blocker.release.countDown();
      }
    } finally {
      blocker.release.countDown();
      CodeInjectionForTesting.remove(injection);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  public void appendWaitingForCapacityDoesNotBlockTermChanges(boolean compose) throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "append-capacity-term-change-" + compose);
    FileUtils.deleteFully(volume);
    final DiskBlocker blocker = new DiskBlocker();
    final CountDownLatch accepted = new CountDownLatch(1);
    final String injection = "SegmentedRaftLogWorker.runWorker";
    CodeInjectionForTesting.put(injection, blocker);
    CodeInjectionForTesting.put(RaftServerImpl.LOG_SYNC, (localId, remoteId, args) -> {
      accepted.countDown();
      return true;
    });
    try (MetadataGateServer follower = newServer(group, volume, compose, properties -> {
      RaftServerConfigKeys.Log.setQueueElementLimit(properties, 1);
      RaftServerConfigKeys.ThreadPool.setServerCached(properties, false);
      RaftServerConfigKeys.ThreadPool.setServerSize(properties, 1);
    })) {
      try {
        follower.start();
        Assertions.assertTrue(blocker.blocked.await(10, TimeUnit.SECONDS));
        final AppendEntriesRequestProto batch = appendEntries(group, 1, 1, 0).toBuilder()
            .addEntries(LogProtoUtils.toLogEntryProto(0, 1, 1))
            .addEntries(LogProtoUtils.toLogEntryProto(0, 1, 2)).build();
        final CompletableFuture<AppendEntriesReplyProto> first = follower.appendEntriesAsync(batch);
        Assertions.assertTrue(accepted.await(10, TimeUnit.SECONDS), "First batch was not accepted");
        Assertions.assertFalse(first.isDone());
        final CompletableFuture<AppendEntriesReplyProto> waiting = follower.appendEntriesAsync(
            appendEntries(group, 1, 2, 3, TermIndex.valueOf(1, 2)));
        // With one server thread, this barrier runs after the second request has reached its capacity wait.
        follower.getServerExecutor().submit(() -> { }).get(5, TimeUnit.SECONDS);
        Assertions.assertFalse(waiting.isDone());
        Assertions.assertEquals(3, follower.getRaftLog().getNextIndex());
        CompletableFuture.runAsync(() -> {
          try {
            follower.changeToFollowerAndPersistMetadata(2, true, Op.REQUEST_VOTE).join();
          } catch (IOException e) {
            throw new CompletionException(e);
          }
        }).get(5, TimeUnit.SECONDS);
        Assertions.assertEquals(2, follower.getState().getCurrentTerm(),
            "Waiting for storage capacity must not retain the server monitor");
        blocker.release.countDown();
        final AppendEntriesReplyProto rejected = waiting.get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(AppendResult.NOT_LEADER, rejected.getResult());
        Assertions.assertEquals(2, rejected.getTerm());
        Assertions.assertEquals(AppendResult.NOT_LEADER, first.get(10, TimeUnit.SECONDS).getResult());
        Assertions.assertEquals(3, follower.getRaftLog().getNextIndex(),
            "A stale request must not append after submission capacity becomes available");
        Assertions.assertEquals(AppendResult.SUCCESS,
            follower.appendEntries(appendEntries(group, 2, 3, 3, TermIndex.valueOf(1, 2))).getResult());
        Assertions.assertTrue(follower.getRaftLog().contains(TermIndex.valueOf(2, 3)));
        Assertions.assertTrue(follower.getRaftLog().getFlushIndex() >= 3);
      } finally {
        blocker.release.countDown();
      }
    } finally {
      blocker.release.countDown();
      CodeInjectionForTesting.remove(injection);
      CodeInjectionForTesting.remove(RaftServerImpl.LOG_SYNC);
    }
  }

  @Test
  @Timeout(30)
  public void closingLogFailsPendingAppendSubmission() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "close-pending-append");
    FileUtils.deleteFully(volume);
    final DiskBlocker blocker = new DiskBlocker();
    final String injection = "SegmentedRaftLogWorker.runWorker";
    CodeInjectionForTesting.put(injection, blocker);
    try (MetadataGateServer follower = newServer(group, volume, true,
        properties -> RaftServerConfigKeys.Log.setQueueElementLimit(properties, 1))) {
      CompletableFuture<Void> closing = null;
      try {
        follower.start();
        Assertions.assertTrue(blocker.blocked.await(10, TimeUnit.SECONDS));
        final RaftLog log = follower.getRaftLog();
        final RaftLog.AppendResult accepted = tryAppend(log, Arrays.asList(LogProtoUtils.toLogEntryProto(0, 1, 0),
            LogProtoUtils.toLogEntryProto(0, 1, 1), LogProtoUtils.toLogEntryProto(0, 1, 2)));
        Assertions.assertTrue(accepted.isAccepted());
        final CompletableFuture<Void> persisted = JavaUtils.allOf(accepted.getFutures());
        final RaftLog.AppendResult retry = tryAppend(log,
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 3)));
        Assertions.assertFalse(retry.isAccepted());
        Assertions.assertFalse(persisted.isDone());
        Assertions.assertFalse(retry.getAvailableFuture().isDone());
        closing = CompletableFuture.runAsync(follower::close);
        Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
            () -> retry.getAvailableFuture().get(5, TimeUnit.SECONDS));
        Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
            () -> persisted.get(5, TimeUnit.SECONDS));
        blocker.release.countDown();
        closing.get(10, TimeUnit.SECONDS);
        Assertions.assertFalse(log.isOpened());
      } finally {
        blocker.release.countDown();
        if (closing != null) {
          closing.get(10, TimeUnit.SECONDS);
        }
      }
    } finally {
      blocker.release.countDown();
      CodeInjectionForTesting.remove(injection);
    }
  }

  @Test
  @Timeout(30)
  public void snapshotInstallationPreservesPendingAppendSuffix() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "snapshot-pending-append-suffix");
    FileUtils.deleteFully(volume);
    final DiskBlocker blocker = new DiskBlocker();
    final String injection = "SegmentedRaftLogWorker.runWorker";
    CodeInjectionForTesting.put(injection, blocker);
    try (MetadataGateServer follower = newServer(group, volume, true,
        properties -> RaftServerConfigKeys.Log.setQueueElementLimit(properties, 1))) {
      try {
        follower.start();
        Assertions.assertTrue(blocker.blocked.await(10, TimeUnit.SECONDS));
        final RaftLog log = follower.getRaftLog();
        final RaftLog.AppendResult accepted = tryAppend(log, Arrays.asList(LogProtoUtils.toLogEntryProto(0, 1, 0),
            LogProtoUtils.toLogEntryProto(0, 1, 1), LogProtoUtils.toLogEntryProto(0, 1, 2),
            LogProtoUtils.toLogEntryProto(0, 1, 3)));
        Assertions.assertTrue(accepted.isAccepted());
        final CompletableFuture<Void> persisted = JavaUtils.allOf(accepted.getFutures());
        Assertions.assertFalse(persisted.isDone());
        final CompletableFuture<Long> snapshot = CompletableFuture.supplyAsync(() -> log.onSnapshotInstalled(1))
            .get(5, TimeUnit.SECONDS);
        Assertions.assertFalse(snapshot.isDone(), "Snapshot persistence must follow the blocked append");
        Assertions.assertFalse(persisted.isDone(), "Snapshot installation must not discard accepted writes");
        Assertions.assertTrue(log.contains(TermIndex.valueOf(1, 2)));
        Assertions.assertTrue(log.contains(TermIndex.valueOf(1, 3)));
        Assertions.assertEquals(4, log.getNextIndex());
        blocker.release.countDown();
        persisted.get(10, TimeUnit.SECONDS);
        snapshot.get(10, TimeUnit.SECONDS);
        final RaftLog.AppendResult following = tryAppend(log,
            Collections.singletonList(LogProtoUtils.toLogEntryProto(1, 1, 4)));
        Assertions.assertTrue(following.isAccepted());
        JavaUtils.allOf(following.getFutures()).get(10, TimeUnit.SECONDS);
        Assertions.assertTrue(log.contains(TermIndex.valueOf(1, 2)));
        Assertions.assertTrue(log.contains(TermIndex.valueOf(1, 3)));
        Assertions.assertTrue(log.contains(TermIndex.valueOf(1, 4)));
        Assertions.assertTrue(log.getFlushIndex() >= 4);
      } finally {
        blocker.release.countDown();
      }
    } finally {
      blocker.release.countDown();
      CodeInjectionForTesting.remove(injection);
    }
  }

  @Test
  @Timeout(30)
  public void appendHookRunsOnlyAfterSubmissionIsAccepted() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "accepted-append-hook");
    FileUtils.deleteFully(volume);
    final AtomicInteger hooks = new AtomicInteger();
    final List<String> callbacks = new ArrayList<>();
    final BaseStateMachine stateMachine = new BaseStateMachine() {
      @Override
      public TransactionContext startTransaction(LogEntryProto entry, RaftPeerRole role) {
        Assertions.assertEquals(entry.getIndex() == 0 ? 1 : 2, hooks.get(),
            "The accepting hook must precede startTransaction");
        callbacks.add("start-" + entry.getIndex());
        return super.startTransaction(entry, role);
      }

      @Override
      public CompletableFuture<?> write(LogEntryProto entry, TransactionContext context) {
        Assertions.assertEquals(entry.getIndex() == 0 ? 1 : 2, hooks.get(),
            "The accepting hook must precede state-machine data writes");
        callbacks.add("write-" + entry.getIndex());
        return CompletableFuture.completedFuture(null);
      }
    };
    final DiskBlocker blocker = new DiskBlocker();
    final String injection = "SegmentedRaftLogWorker.runWorker";
    CodeInjectionForTesting.put(injection, blocker);
    try (MetadataGateServer follower = newServer(group, volume, true,
        properties -> RaftServerConfigKeys.Log.setQueueElementLimit(properties, 1), stateMachine)) {
      try {
        follower.start();
        Assertions.assertTrue(blocker.blocked.await(10, TimeUnit.SECONDS));
        final RaftLog log = follower.getRaftLog();
        final StateMachineLogEntryProto data = StateMachineLogEntryProto.newBuilder()
            .setClientId(ClientId.randomId().toByteString())
            .setLogData(ByteString.copyFromUtf8("entry"))
            .setStateMachineEntry(StateMachineEntryProto.newBuilder()
                .setStateMachineData(ByteString.copyFromUtf8("data"))).build();
        final RaftLog.AppendResult accepted = log.tryAppend(Arrays.asList(LogProtoUtils.toLogEntryProto(data, 1, 0),
            LogProtoUtils.toLogEntryProto(0, 1, 1), LogProtoUtils.toLogEntryProto(0, 1, 2)),
            suffix -> hooks.incrementAndGet());
        Assertions.assertTrue(accepted.isAccepted());
        Assertions.assertEquals(1, hooks.get());
        Assertions.assertEquals(Arrays.asList("start-0", "write-0"), callbacks);
        final List<LogEntryProto> entries = Collections.singletonList(LogProtoUtils.toLogEntryProto(data, 1, 3));
        final RaftLog.AppendResult retry = log.tryAppend(entries, suffix -> hooks.incrementAndGet());
        Assertions.assertFalse(retry.isAccepted());
        Assertions.assertEquals(1, hooks.get(), "A rejected capacity attempt must not run the hook");
        Assertions.assertEquals(Arrays.asList("start-0", "write-0"), callbacks);
        Assertions.assertFalse(log.contains(TermIndex.valueOf(1, 3)));
        blocker.release.countDown();
        retry.getAvailableFuture().get(10, TimeUnit.SECONDS);
        final RaftLog.AppendResult following = log.tryAppend(entries, suffix -> hooks.incrementAndGet());
        Assertions.assertTrue(following.isAccepted());
        Assertions.assertEquals(2, hooks.get());
        Assertions.assertEquals(Arrays.asList("start-0", "write-0", "start-3", "write-3"), callbacks);
        JavaUtils.allOf(accepted.getFutures()).get(10, TimeUnit.SECONDS);
        JavaUtils.allOf(following.getFutures()).get(10, TimeUnit.SECONDS);
      } finally {
        blocker.release.countDown();
      }
    } finally {
      blocker.release.countDown();
      CodeInjectionForTesting.remove(injection);
    }
  }

  @ParameterizedTest
  @CsvSource({"false, false", "false, true", "true, false", "true, true"})
  @Timeout(30)
  public void duplicateAppendPreservesLaterConfiguration(boolean compose, boolean memory) throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "duplicate-configuration-" + compose + "-" + memory);
    FileUtils.deleteFully(volume);
    try (MetadataGateServer follower = newServer(group, volume, compose,
        properties -> RaftServerConfigKeys.Log.setUseMemory(properties, memory))) {
      follower.start();
      Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(appendEntries(group, 1, 0, 0)).getResult());
      final AppendEntriesRequestProto first = appendEntries(group, 1, 1, 1, TermIndex.valueOf(1, 0));
      final AppendEntriesRequestProto both = first.toBuilder()
          .addEntries(LogProtoUtils.toLogEntryProto(follower.getState().getRaftConf(), 1L, 2)).build();
      Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(both).getResult());
      Assertions.assertEquals(2, follower.getState().getRaftConf().getLogEntryIndex());

      final AppendEntriesRequestProto duplicate = first.toBuilder()
          .setServerRequest(first.getServerRequest().toBuilder().setCallId(2)).build();
      Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(duplicate).getResult());
      Assertions.assertTrue(follower.getRaftLog().contains(TermIndex.valueOf(1, 2)));
      Assertions.assertEquals(2, follower.getState().getRaftConf().getLogEntryIndex());

      // A real conflict following a matching prefix must still remove the replaced configuration.
      final AppendEntriesRequestProto conflict = first.toBuilder().setLeaderTerm(2)
          .setServerRequest(first.getServerRequest().toBuilder().setCallId(3))
          .addEntries(LogProtoUtils.toLogEntryProto(0, 2, 2)).build();
      Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(conflict).getResult());
      Assertions.assertTrue(follower.getRaftLog().contains(TermIndex.valueOf(2, 2)));
      Assertions.assertEquals(RaftLog.INVALID_LOG_INDEX, follower.getState().getRaftConf().getLogEntryIndex());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  public void acceptedConfigurationIsVisibleToStateMachineCallbacks(boolean compose) throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "configuration-before-append-callbacks-" + compose);
    FileUtils.deleteFully(volume);
    final AtomicReference<MetadataGateServer> server = new AtomicReference<>();
    final List<String> callbacks = new ArrayList<>();
    final BaseStateMachine stateMachine = new BaseStateMachine() {
      @Override
      public TransactionContext startTransaction(LogEntryProto entry, RaftPeerRole role) {
        Assertions.assertEquals(1, server.get().getState().getRaftConf().getLogEntryIndex(),
            "The accepted configuration must be installed before startTransaction");
        callbacks.add("start");
        return super.startTransaction(entry, role);
      }

      @Override
      public CompletableFuture<?> write(LogEntryProto entry, TransactionContext context) {
        Assertions.assertEquals(1, server.get().getState().getRaftConf().getLogEntryIndex(),
            "The accepted configuration must be installed before state-machine data writes");
        callbacks.add("write");
        return CompletableFuture.completedFuture(null);
      }
    };
    try (MetadataGateServer follower = newServer(group, volume, compose, properties -> { }, stateMachine)) {
      server.set(follower);
      follower.start();
      Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(appendEntries(group, 1, 0, 0)).getResult());
      final StateMachineLogEntryProto data = StateMachineLogEntryProto.newBuilder()
          .setClientId(ClientId.randomId().toByteString())
          .setLogData(ByteString.copyFromUtf8("entry"))
          .setStateMachineEntry(StateMachineEntryProto.newBuilder()
              .setStateMachineData(ByteString.copyFromUtf8("data"))).build();
      final AppendEntriesRequestProto request = appendEntries(group, 1, 1, 1, TermIndex.valueOf(1, 0)).toBuilder()
          .clearEntries()
          .addEntries(LogProtoUtils.toLogEntryProto(follower.getState().getRaftConf(), 1L, 1))
          .addEntries(LogProtoUtils.toLogEntryProto(data, 1, 2)).build();
      Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(request).getResult());
      Assertions.assertEquals(Arrays.asList("start", "write"), callbacks);
      Assertions.assertEquals(1, follower.getState().getRaftConf().getLogEntryIndex());
      Assertions.assertTrue(follower.getRaftLog().getFlushIndex() >= 2);
    }
  }

  @Test
  @Timeout(30)
  public void firstAppendWaitsForItsAsyncFlush() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "first-append-async-flush");
    FileUtils.deleteFully(volume);
    final CompletableFuture<Void> flush = new CompletableFuture<>();
    final CountDownLatch followingFlush = new CountDownLatch(1);
    final BaseStateMachine stateMachine = new BaseStateMachine() {
      @Override
      public CompletableFuture<Void> flush(long index) {
        if (index == 1) {
          followingFlush.countDown();
        }
        return flush;
      }
    };
    try (MetadataGateServer follower = newServer(group, volume, false, properties -> {
      RaftServerConfigKeys.Log.setAsyncFlushEnabled(properties, true);
      RaftServerConfigKeys.Log.StateMachineData.setSync(properties, false);
      RaftServerConfigKeys.Log.setForceSyncNum(properties, 1);
    }, stateMachine)) {
      try {
        follower.start();
        final RaftLog log = follower.getRaftLog();
        final List<CompletableFuture<Long>> first = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 0)));
        final List<CompletableFuture<Long>> following = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 1)));
        // The worker has finished the first WriteLog task before invoking the following entry's flush.
        Assertions.assertTrue(followingFlush.await(10, TimeUnit.SECONDS));
        final CompletableFuture<Void> firstPersisted = JavaUtils.allOf(first);
        Assertions.assertFalse(firstPersisted.isDone(), "Index zero must not complete before its async flush");
        Assertions.assertEquals(-1, log.getFlushIndex());
        flush.complete(null);
        firstPersisted.get(10, TimeUnit.SECONDS);
        JavaUtils.allOf(following).get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(1, log.getFlushIndex());
      } finally {
        flush.complete(null);
      }
    }
  }

  @Test
  @Timeout(30)
  public void replacementAppendWaitsForItsOwnAsyncFlush() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "replacement-append-async-flush");
    FileUtils.deleteFully(volume);
    final CompletableFuture<Void> oldFlush = new CompletableFuture<>();
    final CompletableFuture<Void> replacementFlush = new CompletableFuture<>();
    final CountDownLatch oldFlushing = new CountDownLatch(1);
    final CountDownLatch replacementFlushing = new CountDownLatch(1);
    final CountDownLatch followingFlushing = new CountDownLatch(1);
    final AtomicInteger flushesAtOne = new AtomicInteger();
    final BaseStateMachine stateMachine = new BaseStateMachine() {
      @Override
      public CompletableFuture<Void> flush(long index) {
        if (index == 1 && flushesAtOne.incrementAndGet() == 1) {
          oldFlushing.countDown();
          return oldFlush;
        }
        if (index == 1) {
          replacementFlushing.countDown();
          return replacementFlush;
        }
        if (index == 2) {
          followingFlushing.countDown();
          return replacementFlush;
        }
        return CompletableFuture.completedFuture(null);
      }
    };
    try (MetadataGateServer follower = newServer(group, volume, false, properties -> {
      RaftServerConfigKeys.Log.setAsyncFlushEnabled(properties, true);
      RaftServerConfigKeys.Log.StateMachineData.setSync(properties, false);
      RaftServerConfigKeys.Log.setForceSyncNum(properties, 1);
    }, stateMachine)) {
      try {
        follower.start();
        final RaftLog log = follower.getRaftLog();
        final List<CompletableFuture<Long>> initial = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 0)));
        JavaUtils.allOf(initial).get(10, TimeUnit.SECONDS);
        final List<CompletableFuture<Long>> old = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 1)));
        final CompletableFuture<Void> oldPersisted = JavaUtils.allOf(old);
        Assertions.assertTrue(oldFlushing.await(10, TimeUnit.SECONDS));
        Assertions.assertFalse(oldPersisted.isDone());
        final List<CompletableFuture<Long>> replacement = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 2, 1)));
        final List<CompletableFuture<Long>> following = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 2, 2)));
        oldFlush.complete(null);
        oldPersisted.get(10, TimeUnit.SECONDS);
        Assertions.assertTrue(replacementFlushing.await(10, TimeUnit.SECONDS));
        // This callback proves the replacement's WriteLog.done() has run while its own flush remains gated.
        Assertions.assertTrue(followingFlushing.await(10, TimeUnit.SECONDS));
        final CompletableFuture<Void> replacementPersisted = JavaUtils.allOf(replacement);
        Assertions.assertFalse(replacementPersisted.isDone(),
            "An old-generation flush must not make the replacement at the same index durable");
        Assertions.assertFalse(replacementFlush.isDone());
        replacementFlush.complete(null);
        replacementPersisted.get(10, TimeUnit.SECONDS);
        JavaUtils.allOf(following).get(10, TimeUnit.SECONDS);
        Assertions.assertTrue(log.contains(TermIndex.valueOf(2, 1)));
        Assertions.assertTrue(log.contains(TermIndex.valueOf(2, 2)));
        Assertions.assertEquals(2, log.getFlushIndex());
      } finally {
        oldFlush.complete(null);
        replacementFlush.complete(null);
      }
    }
  }

  @Test
  @Timeout(30)
  public void asyncFlushCompletionsPreserveTheDurablePrefix() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "ordered-async-flush-completions");
    FileUtils.deleteFully(volume);
    final CompletableFuture<Void> earlierFlush = new CompletableFuture<>();
    final CompletableFuture<Void> laterFlush = new CompletableFuture<>();
    final CountDownLatch earlierFlushing = new CountDownLatch(1);
    final CountDownLatch laterFlushing = new CountDownLatch(1);
    final CountDownLatch followingForce = new CountDownLatch(1);
    final AtomicInteger forces = new AtomicInteger();
    final BaseStateMachine stateMachine = new BaseStateMachine() {
      @Override
      public CompletableFuture<Void> flush(long index) {
        if (index == 1) {
          earlierFlushing.countDown();
          return earlierFlush;
        }
        if (index == 2) {
          laterFlushing.countDown();
          return laterFlush;
        }
        return index >= 3 ? earlierFlush : CompletableFuture.completedFuture(null);
      }
    };
    final String injection = "BufferedWriteChannel.fileChannelForce";
    CodeInjectionForTesting.put(injection, (localId, remoteId, args) -> {
      if (Thread.currentThread().getName().endsWith("-flush") && forces.incrementAndGet() == 4) {
        followingForce.countDown();
      }
      return false;
    });
    try (MetadataGateServer follower = newServer(group, volume, false, properties -> {
      RaftServerConfigKeys.Log.setAsyncFlushEnabled(properties, true);
      RaftServerConfigKeys.Log.StateMachineData.setSync(properties, false);
      RaftServerConfigKeys.Log.setForceSyncNum(properties, 1);
    }, stateMachine)) {
      try {
        follower.start();
        final RaftLog log = follower.getRaftLog();
        final List<CompletableFuture<Long>> initial = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 0)));
        JavaUtils.allOf(initial).get(10, TimeUnit.SECONDS);
        final List<CompletableFuture<Long>> earlier = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 1)));
        Assertions.assertTrue(earlierFlushing.await(10, TimeUnit.SECONDS));
        final List<CompletableFuture<Long>> later = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 2)));
        Assertions.assertTrue(laterFlushing.await(10, TimeUnit.SECONDS));
        laterFlush.complete(null);
        final List<CompletableFuture<Long>> following = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 3)));
        // The single flush executor reaches this force only after completing the earlier file-force callbacks.
        Assertions.assertTrue(followingForce.await(10, TimeUnit.SECONDS));
        Assertions.assertFalse(earlierFlush.isDone());
        Assertions.assertFalse(JavaUtils.allOf(earlier).isDone());
        Assertions.assertFalse(JavaUtils.allOf(later).isDone(),
            "Completing a later flush must not acknowledge entries whose earlier flush is still pending");
        Assertions.assertEquals(0, log.getFlushIndex());
        earlierFlush.complete(null);
        JavaUtils.allOf(earlier).get(10, TimeUnit.SECONDS);
        JavaUtils.allOf(later).get(10, TimeUnit.SECONDS);
        JavaUtils.allOf(following).get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(3, log.getFlushIndex());
      } finally {
        earlierFlush.complete(null);
        laterFlush.complete(null);
      }
    } finally {
      earlierFlush.complete(null);
      laterFlush.complete(null);
      CodeInjectionForTesting.remove(injection);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  public void heartbeatCannotCommitReplacementUsingOldFlushIndex(boolean compose) throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "heartbeat-old-flush-index-" + compose);
    FileUtils.deleteFully(volume);
    final DiskBlocker blocker = new DiskBlocker();
    final String injection = "BufferedWriteChannel.fileChannelForce";
    try (MetadataGateServer follower = newServer(group, volume, compose, properties -> {
      RaftServerConfigKeys.Log.setAsyncFlushEnabled(properties, false);
      RaftServerConfigKeys.Log.setForceSyncNum(properties, 1);
    })) {
      try {
        follower.start();
        final AppendEntriesRequestProto initial = appendEntries(group, 1, 0, 0).toBuilder()
            .addEntries(LogProtoUtils.toLogEntryProto(0, 1, 1))
            .addEntries(LogProtoUtils.toLogEntryProto(0, 1, 2)).build();
        Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(initial).getResult());
        final RaftLog log = follower.getRaftLog();
        Assertions.assertEquals(2, log.getFlushIndex());
        Assertions.assertEquals(0, log.getLastCommittedIndex());
        CodeInjectionForTesting.put(injection, (localId, remoteId, args) -> {
          blocker.execute(localId, remoteId, args);
          return false;
        });
        final List<CompletableFuture<Long>> marker = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 3)));
        Assertions.assertTrue(blocker.blocked.await(10, TimeUnit.SECONDS), "The marker did not block the disk worker");
        final AppendEntriesRequestProto replacement = appendEntries(group, 2, 1, 1, TermIndex.valueOf(1, 0))
            .toBuilder().addEntries(LogProtoUtils.toLogEntryProto(0, 2, 2)).build();
        final CompletableFuture<AppendEntriesReplyProto> replacementReply = follower.appendEntriesAsync(replacement);
        JavaUtils.attemptUntilTrue(() -> log.contains(TermIndex.valueOf(2, 2)), 1000,
            TimeDuration.valueOf(10, TimeUnit.MILLISECONDS), "replacement visible in the log", null);
        Assertions.assertTrue(log.contains(TermIndex.valueOf(2, 1)));
        Assertions.assertTrue(log.contains(TermIndex.valueOf(2, 2)));
        Assertions.assertFalse(replacementReply.isDone(),
            "The replacement cannot be durable while the worker is blocked");
        final AppendEntriesRequestProto heartbeat = appendEntries(group, 2, 2, 3, TermIndex.valueOf(2, 2))
            .toBuilder().clearEntries().setLeaderCommit(2).build();
        Assertions.assertEquals(AppendResult.SUCCESS,
            follower.appendEntriesAsync(heartbeat).get(5, TimeUnit.SECONDS).getResult());
        Assertions.assertEquals(0, log.getLastCommittedIndex(),
            "A heartbeat must not use the old suffix's flush index to commit its unpersisted replacement");
        blocker.release.countDown();
        Assertions.assertEquals(AppendResult.SUCCESS, replacementReply.get(10, TimeUnit.SECONDS).getResult());
        JavaUtils.allOf(marker).handle((ignored, failure) -> null).get(10, TimeUnit.SECONDS);
        Assertions.assertTrue(log.getFlushIndex() >= 2);
        Assertions.assertEquals(AppendResult.SUCCESS, follower.appendEntries(heartbeat.toBuilder()
            .setServerRequest(heartbeat.getServerRequest().toBuilder().setCallId(3)).build()).getResult());
        Assertions.assertEquals(2, log.getLastCommittedIndex());
        Assertions.assertTrue(log.contains(TermIndex.valueOf(2, 1)));
        Assertions.assertTrue(log.contains(TermIndex.valueOf(2, 2)));
        Assertions.assertEquals(3, log.getNextIndex(), "The obsolete uncommitted suffix must remain truncated");
      } finally {
        blocker.release.countDown();
        CodeInjectionForTesting.remove(injection);
      }
    }
  }

  @Test
  @Timeout(30)
  public void truncatingEntireLogResetsItsDurablePrefix() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "truncate-entire-durable-prefix");
    FileUtils.deleteFully(volume);
    final AtomicBoolean replacing = new AtomicBoolean();
    final CompletableFuture<Void> replacementFlush = new CompletableFuture<>();
    final CountDownLatch followingFlushing = new CountDownLatch(1);
    final BaseStateMachine stateMachine = new BaseStateMachine() {
      @Override
      public CompletableFuture<Void> flush(long index) {
        if (replacing.get()) {
          if (index == 1) {
            followingFlushing.countDown();
          }
          return replacementFlush;
        }
        return CompletableFuture.completedFuture(null);
      }
    };
    try (MetadataGateServer follower = newServer(group, volume, false, properties -> {
      RaftServerConfigKeys.Log.setAsyncFlushEnabled(properties, true);
      RaftServerConfigKeys.Log.StateMachineData.setSync(properties, false);
      RaftServerConfigKeys.Log.setForceSyncNum(properties, 1);
    }, stateMachine)) {
      try {
        follower.start();
        final RaftLog log = follower.getRaftLog();
        final List<CompletableFuture<Long>> initial = log.append(Arrays.asList(LogProtoUtils.toLogEntryProto(0, 1, 0),
            LogProtoUtils.toLogEntryProto(0, 1, 1), LogProtoUtils.toLogEntryProto(0, 1, 2)));
        JavaUtils.allOf(initial).get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(2, log.getFlushIndex());
        log.truncate(0).get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(-1, log.getFlushIndex(),
            "Deleting all segments must not publish the deleted segment's old end index as durable");
        Assertions.assertEquals(0, log.getNextIndex());
        replacing.set(true);
        final List<CompletableFuture<Long>> replacement = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 2, 0)));
        final List<CompletableFuture<Long>> following = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 2, 1)));
        Assertions.assertTrue(followingFlushing.await(10, TimeUnit.SECONDS));
        final CompletableFuture<Void> persisted = JavaUtils.allOf(replacement);
        Assertions.assertFalse(persisted.isDone(), "The replacement at index zero must wait for its own flush");
        Assertions.assertEquals(-1, log.getFlushIndex());
        replacementFlush.complete(null);
        persisted.get(10, TimeUnit.SECONDS);
        JavaUtils.allOf(following).get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(1, log.getFlushIndex());
        Assertions.assertTrue(log.contains(TermIndex.valueOf(2, 0)));
        Assertions.assertTrue(log.contains(TermIndex.valueOf(2, 1)));
      } finally {
        replacementFlush.complete(null);
      }
    }
  }

  @Test
  @Timeout(30)
  public void noOpTruncateRetainsPendingDurabilityUpdates() throws Exception {
    final RaftGroup group = RaftGroup.valueOf(RaftGroupId.randomId(),
        Arrays.asList(peer(LEADER), peer(FOLLOWER), peer(CANDIDATE)));
    final File volume = new File(getTestDir(), "noop-truncate-pending-durability");
    FileUtils.deleteFully(volume);
    final CompletableFuture<Void> flush = new CompletableFuture<>();
    final CountDownLatch flushing = new CountDownLatch(1);
    final BaseStateMachine stateMachine = new BaseStateMachine() {
      @Override
      public CompletableFuture<Void> flush(long index) {
        if (index == 1) {
          flushing.countDown();
          return flush;
        }
        return CompletableFuture.completedFuture(null);
      }
    };
    try (MetadataGateServer follower = newServer(group, volume, false, properties -> {
      RaftServerConfigKeys.Log.setAsyncFlushEnabled(properties, true);
      RaftServerConfigKeys.Log.StateMachineData.setSync(properties, false);
      RaftServerConfigKeys.Log.setForceSyncNum(properties, 1);
    }, stateMachine)) {
      try {
        follower.start();
        final RaftLog log = follower.getRaftLog();
        final List<CompletableFuture<Long>> initial = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 0)));
        JavaUtils.allOf(initial).get(10, TimeUnit.SECONDS);
        final List<CompletableFuture<Long>> pending = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 1)));
        Assertions.assertTrue(flushing.await(10, TimeUnit.SECONDS));
        final CompletableFuture<Void> persisted = JavaUtils.allOf(pending);
        Assertions.assertFalse(persisted.isDone());
        log.truncate(2).get(5, TimeUnit.SECONDS);
        Assertions.assertEquals(2, log.getNextIndex(), "Truncating beyond the log must preserve its entries");
        Assertions.assertTrue(log.contains(TermIndex.valueOf(1, 1)));
        Assertions.assertFalse(persisted.isDone());
        flush.complete(null);
        persisted.get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(1, log.getFlushIndex(),
            "A no-op truncation must not detach the pending entry from durable-prefix advancement");
        final List<CompletableFuture<Long>> following = log.append(
            Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 1, 2)));
        JavaUtils.allOf(following).get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(2, log.getFlushIndex());
      } finally {
        flush.complete(null);
      }
    }
  }

  private static RaftLog.AppendResult tryAppend(RaftLog log, List<LogEntryProto> entries) {
    return log.tryAppend(entries, ignored -> { });
  }

  /** Hold all disk work so accepted log entries remain unflushed. */
  private static final class DiskBlocker implements CodeInjectionForTesting.Code {
    private final CountDownLatch blocked = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @Override
    public boolean execute(Object localId, Object remoteId, Object... args) {
      blocked.countDown();
      try {
        if (!release.await(20, TimeUnit.SECONDS)) {
          throw new AssertionError("timed out waiting to release the disk worker");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("interrupted while blocking the disk worker", e);
      }
      return true;
    }
  }

  /** Pause accepted appends before they join the log's composed append queue. */
  private static final class MetadataGateServer extends RaftServerImpl {
    private final AtomicBoolean holdNextAppend = new AtomicBoolean();
    private final CountDownLatch accepted = new CountDownLatch(1);
    private final CompletableFuture<Void> resume = new CompletableFuture<>();

    MetadataGateServer(RaftGroup group, RaftServerProxy proxy) throws IOException {
      this(group, proxy, new BaseStateMachine());
    }

    MetadataGateServer(RaftGroup group, RaftServerProxy proxy, BaseStateMachine stateMachine) throws IOException {
      super(group, stateMachine, proxy, RaftStorage.StartupOption.FORMAT);
    }

    @Override
    synchronized CompletableFuture<Void> changeToFollowerAndPersistMetadata(long term, boolean allowListener,
        Object reason) throws IOException {
      final CompletableFuture<Void> persisted = super.changeToFollowerAndPersistMetadata(term, allowListener, reason);
      if (reason == Op.APPEND_ENTRIES && holdNextAppend.compareAndSet(true, false)) {
        accepted.countDown();
        return persisted.thenCompose(ignored -> resume);
      }
      return persisted;
    }
  }

  /** Blocks the follower's RaftLog append for non-heartbeat appends until released. */
  private static final class AppendBlocker implements CodeInjectionForTesting.Code {
    private final AtomicBoolean blockedOnce = new AtomicBoolean();
    private final CountDownLatch blocked = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @Override
    public boolean execute(Object localId, Object remoteId, Object... args) {
      if (!blockedOnce.compareAndSet(false, true) || args.length < 1 || !(args[0] instanceof List)) {
        return false;
      }
      blocked.countDown();
      try {
        if (!release.await(30, TimeUnit.SECONDS)) {
          throw new AssertionError("timed out waiting to release the blocked append");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("interrupted while blocking the append", e);
      }
      return true;
    }

    boolean awaitBlocked(long timeout, TimeUnit unit) throws InterruptedException {
      return blocked.await(timeout, unit);
    }

    void release() {
      release.countDown();
    }
  }

  private static RaftPeer peer(RaftPeerId id) {
    return RaftPeer.newBuilder().setId(id).setAddress("127.0.0.1:0").build();
  }

  private static MetadataGateServer newServer(RaftGroup group, File storageVolume) throws IOException {
    return newServer(group, storageVolume, true);
  }

  private static MetadataGateServer newServer(RaftGroup group, File storageVolume, boolean compose) throws IOException {
    return newServer(group, storageVolume, compose, properties -> { });
  }

  private static MetadataGateServer newServer(RaftGroup group, File storageVolume, boolean compose,
      Consumer<RaftProperties> configure) throws IOException {
    return newServer(group, storageVolume, compose, configure, new BaseStateMachine());
  }

  private static MetadataGateServer newServer(RaftGroup group, File storageVolume, boolean compose,
      Consumer<RaftProperties> configure, BaseStateMachine stateMachine) throws IOException {
    final RaftProperties properties = new RaftProperties();
    RaftServerConfigKeys.setStorageDir(properties, Collections.singletonList(storageVolume));
    RaftServerConfigKeys.Log.setAppendEntriesComposeEnabled(properties, compose);
    RaftServerConfigKeys.Rpc.setTimeoutMin(properties, TimeDuration.valueOf(60, TimeUnit.SECONDS));
    RaftServerConfigKeys.Rpc.setTimeoutMax(properties, TimeDuration.valueOf(61, TimeUnit.SECONDS));
    RaftServerConfigKeys.Rpc.setFirstElectionTimeoutMin(properties, TimeDuration.valueOf(60, TimeUnit.SECONDS));
    RaftServerConfigKeys.Rpc.setFirstElectionTimeoutMax(properties, TimeDuration.valueOf(61, TimeUnit.SECONDS));
    configure.accept(properties);

    final RaftServerProxy proxy = Mockito.mock(RaftServerProxy.class);
    Mockito.when(proxy.getId()).thenReturn(FOLLOWER);
    Mockito.when(proxy.getPeer()).thenReturn(group.getPeer(FOLLOWER));
    Mockito.when(proxy.getProperties()).thenReturn(properties);
    Mockito.when(proxy.getThreadGroup()).thenReturn(new ThreadGroup("stale-append-reply"));
    Mockito.when(proxy.getServerRpc()).thenReturn(Mockito.mock(RaftServerRpc.class));
    return new MetadataGateServer(group, proxy, stateMachine);
  }

  private static AppendEntriesRequestProto appendEntries(RaftGroup group, long term, long callId, long index) {
    return appendEntries(group, term, callId, index, null);
  }

  private static AppendEntriesRequestProto appendEntries(RaftGroup group, long term, long callId, long index,
      TermIndex previous) {
    final AppendEntriesRequestProto.Builder b = AppendEntriesRequestProto.newBuilder()
        .setServerRequest(RaftRpcRequestProto.newBuilder()
            .setRequestorId(LEADER.toByteString())
            .setReplyId(FOLLOWER.toByteString())
            .setRaftGroupId(RaftGroupIdProto.newBuilder().setId(group.getGroupId().toByteString()).build())
            .setCallId(callId)
            .build())
        .setLeaderTerm(term)
        .setLeaderCommit(0)
        .addEntries(LogProtoUtils.toLogEntryProto(0, term, index));
    if (previous != null) {
      b.setPreviousLog(previous.toProto());
    }
    return b.build();
  }
}
