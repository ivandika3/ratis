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
package org.apache.ratis.server.raftlog.segmented;

import org.apache.ratis.BaseTest;
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.proto.RaftProtos.LogEntryProto;
import org.apache.ratis.protocol.RaftGroupId;
import org.apache.ratis.protocol.RaftGroupMemberId;
import org.apache.ratis.protocol.RaftPeerId;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.server.protocol.TermIndex;
import org.apache.ratis.server.raftlog.RaftLog;
import org.apache.ratis.server.storage.RaftStorage;
import org.apache.ratis.server.storage.RaftStorageTestUtils;
import org.apache.ratis.statemachine.StateMachine;
import org.apache.ratis.statemachine.impl.BaseStateMachine;
import org.apache.ratis.util.CodeInjectionForTesting;
import org.apache.ratis.util.JavaUtils;
import org.apache.ratis.util.TimeDuration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

public class TestReadIndexCommit extends BaseTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  public void testCommitWaitsForTruncationOfFlushedSuffix(boolean readLockEnabled) throws Exception {
    final File directory = new File(getTestDir(), Boolean.toString(readLockEnabled));
    final RaftProperties properties = new RaftProperties();
    RaftServerConfigKeys.Log.setReadLockEnabled(properties, readLockEnabled);
    final RaftGroupMemberId memberId = RaftGroupMemberId.valueOf(RaftPeerId.valueOf("s0"), RaftGroupId.randomId());
    try (SegmentedRaftLog log = newLog(directory, memberId, properties, null)) {
      log.open(RaftLog.INVALID_LOG_INDEX, null);
      log.append(Arrays.asList(entry(1, 0), entry(1, 1))).forEach(CompletableFuture::join);
      Assertions.assertEquals(1, log.getFlushIndex());
    }

    final CountDownLatch blocked = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    CodeInjectionForTesting.put(SegmentedRaftLogWorker.RUN_WORKER, (local, remote, args) -> {
      blocked.countDown();
      try {
        Assertions.assertTrue(release.await(10, TimeUnit.SECONDS));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
      return true;
    });
    try (SegmentedRaftLog log = newLog(directory, memberId, properties, null)) {
      log.open(RaftLog.INVALID_LOG_INDEX, null);
      final List<CompletableFuture<Long>> append;
      try {
        Assertions.assertTrue(blocked.await(10, TimeUnit.SECONDS));
        append = log.append(Collections.singletonList(entry(2, 1)));
        Assertions.assertEquals(TermIndex.valueOf(2, 1), log.getTermIndex(1));
        Assertions.assertEquals(1, log.getFlushIndex(), "flush index still describes the old suffix");
        Assertions.assertFalse(log.updateCommitIndex(TermIndex.valueOf(2, 1)),
            "the replacement is cached but not yet durable");
        Assertions.assertEquals(-1, log.getLastCommittedIndex());
      } finally {
        release.countDown();
      }
      CompletableFuture.allOf(append.toArray(new CompletableFuture<?>[0])).get(10, TimeUnit.SECONDS);
      Assertions.assertTrue(log.updateCommitIndex(TermIndex.valueOf(2, 1)));
      Assertions.assertEquals(1, log.getLastCommittedIndex());
    } finally {
      release.countDown();
      CodeInjectionForTesting.remove(SegmentedRaftLogWorker.RUN_WORKER);
    }
  }

  @Test
  @Timeout(30)
  public void testCommitWaitsForReplacementFlushAfterOldAsyncFlush() throws Exception {
    final RaftProperties properties = new RaftProperties();
    RaftServerConfigKeys.Log.setAsyncFlushEnabled(properties, true);
    RaftServerConfigKeys.Log.setForceSyncNum(properties, 1);
    RaftServerConfigKeys.Log.StateMachineData.setSync(properties, false);
    final CompletableFuture<Void> oldFlush = new CompletableFuture<>();
    final CompletableFuture<Void> replacementFlush = new CompletableFuture<>();
    final CountDownLatch oldFlushScheduled = new CountDownLatch(1);
    final CountDownLatch replacementFlushScheduled = new CountDownLatch(1);
    final AtomicInteger flushCount = new AtomicInteger();
    final StateMachine.DataApi data = new StateMachine.DataApi() {
      @Override
      public CompletableFuture<Void> flush(long index) {
        if (index != 1) {
          return CompletableFuture.completedFuture(null);
        }
        if (flushCount.incrementAndGet() == 1) {
          oldFlushScheduled.countDown();
          return oldFlush;
        }
        replacementFlushScheduled.countDown();
        return replacementFlush;
      }
    };
    final StateMachine stateMachine = new BaseStateMachine() {
      @Override
      public DataApi data() {
        return data;
      }
    };
    final RaftGroupMemberId memberId = RaftGroupMemberId.valueOf(RaftPeerId.valueOf("s0"), RaftGroupId.randomId());
    try (SegmentedRaftLog log = newLog(getTestDir(), memberId, properties, stateMachine)) {
      log.open(RaftLog.INVALID_LOG_INDEX, null);
      log.append(Collections.singletonList(entry(1, 0))).forEach(CompletableFuture::join);
      log.append(Collections.singletonList(entry(1, 1)));
      Assertions.assertTrue(oldFlushScheduled.await(10, TimeUnit.SECONDS));
      final List<CompletableFuture<Long>> append = log.append(Collections.singletonList(entry(2, 1)));
      append.get(0).get(10, TimeUnit.SECONDS);
      Assertions.assertTrue(replacementFlushScheduled.await(10, TimeUnit.SECONDS));
      Assertions.assertFalse(oldFlush.isDone(), "the old state-machine flush survives truncation");
      Assertions.assertFalse(replacementFlush.isDone());
      Assertions.assertEquals(TermIndex.valueOf(2, 1), log.getTermIndex(1));

      oldFlush.complete(null);
      JavaUtils.attempt(() -> Assertions.assertEquals(1, log.getFlushIndex()),
          100, TimeDuration.valueOf(100, TimeUnit.MILLISECONDS), "old async flush completed", LOG);
      Assertions.assertFalse(log.updateCommitIndex(TermIndex.valueOf(2, 1)),
          "the old flush must not establish durability of the replacement");
      Assertions.assertEquals(-1, log.getLastCommittedIndex());

      replacementFlush.complete(null);
      JavaUtils.attempt(() -> Assertions.assertTrue(log.updateCommitIndex(TermIndex.valueOf(2, 1))),
          100, TimeDuration.valueOf(100, TimeUnit.MILLISECONDS), "replacement async flush completed", LOG);
      Assertions.assertEquals(1, log.getLastCommittedIndex());
    } finally {
      oldFlush.complete(null);
      replacementFlush.complete(null);
    }
  }

  static Stream<Arguments> flushModes() {
    return Stream.of(false, true).flatMap(readLock -> Stream.of("sync", "async", "unsafe")
        .map(mode -> Arguments.of(readLock, mode)));
  }

  @ParameterizedTest
  @MethodSource("flushModes")
  @Timeout(30)
  public void testCommitWaitsForRestoredSuffixFlush(boolean readLockEnabled, String mode) throws Exception {
    final File directory = new File(getTestDir(), readLockEnabled + "-" + mode);
    final RaftGroupMemberId memberId = RaftGroupMemberId.valueOf(RaftPeerId.valueOf("s0"), RaftGroupId.randomId());
    try (SegmentedRaftLog log = newLog(directory, memberId, new RaftProperties(), null)) {
      log.open(RaftLog.INVALID_LOG_INDEX, null);
      log.append(Arrays.asList(entry(2, 0), entry(2, 1))).forEach(CompletableFuture::join);
    }

    final RaftProperties properties = new RaftProperties();
    RaftServerConfigKeys.Log.setReadLockEnabled(properties, readLockEnabled);
    RaftServerConfigKeys.Log.setAsyncFlushEnabled(properties, "async".equals(mode));
    RaftServerConfigKeys.Log.setUnsafeFlushEnabled(properties, "unsafe".equals(mode));
    final CompletableFuture<Void> truncate = new CompletableFuture<>();
    final StateMachine.DataApi data = new StateMachine.DataApi() {
      @Override
      public CompletableFuture<Void> truncate(long index) {
        return truncate;
      }
    };
    final StateMachine stateMachine = new BaseStateMachine() {
      @Override
      public DataApi data() {
        return data;
      }
    };
    try (SegmentedRaftLog log = newLog(directory, memberId, properties, stateMachine)) {
      log.open(RaftLog.INVALID_LOG_INDEX, null);
      try {
        final List<CompletableFuture<Long>> replacement = log.append(Collections.singletonList(entry(3, 1)));
        // The worker removes entry 1 on disk, then waits for state-machine truncation before lowering flushIndex.
        final File retained = new File(new File(directory, "current"), "log_0-0");
        JavaUtils.attempt(() -> Assertions.assertTrue(retained.exists()),
            100, TimeDuration.valueOf(100, TimeUnit.MILLISECONDS), "physical suffix truncation", LOG);
        final List<CompletableFuture<Long>> restored = log.append(Collections.singletonList(entry(2, 1)));
        Assertions.assertEquals(TermIndex.valueOf(2, 1), log.getTermIndex(1));
        Assertions.assertEquals(1, log.getFlushIndex());
        Assertions.assertFalse(log.updateCommitIndex(TermIndex.valueOf(2, 1)),
            "the old marker must not certify the restored cache entry before it is persisted again");
        Assertions.assertEquals(-1, log.getLastCommittedIndex());
        truncate.complete(null);
        CompletableFuture.allOf(Stream.concat(replacement.stream(), restored.stream())
            .toArray(CompletableFuture<?>[]::new)).get(10, TimeUnit.SECONDS);
        JavaUtils.attempt(() -> Assertions.assertTrue(log.updateCommitIndex(TermIndex.valueOf(2, 1))),
            100, TimeDuration.valueOf(100, TimeUnit.MILLISECONDS), "restored suffix flushed", LOG);
      } finally {
        truncate.complete(null);
      }
    }
    try (SegmentedRaftLog log = newLog(directory, memberId, new RaftProperties(), null)) {
      log.open(RaftLog.INVALID_LOG_INDEX, null);
      Assertions.assertEquals(TermIndex.valueOf(2, 1), log.getTermIndex(1));
      Assertions.assertTrue(log.updateCommitIndex(TermIndex.valueOf(2, 1)));
    }
  }

  @ParameterizedTest
  @CsvSource({"false, async", "false, unsafe", "true, async", "true, unsafe"})
  @Timeout(30)
  public void testOldFlushCannotCertifyRestoredSuffix(boolean queueWrites, String mode) throws Exception {
    final File directory = new File(getTestDir(), queueWrites + "-" + mode);
    final RaftProperties properties = new RaftProperties();
    RaftServerConfigKeys.Log.setAsyncFlushEnabled(properties, "async".equals(mode));
    RaftServerConfigKeys.Log.setUnsafeFlushEnabled(properties, "unsafe".equals(mode));
    RaftServerConfigKeys.Log.setForceSyncNum(properties, 1);
    RaftServerConfigKeys.Log.StateMachineData.setSync(properties, false);
    final CompletableFuture<Void> oldFlush = new CompletableFuture<>();
    final CompletableFuture<Void> replacementFlush = new CompletableFuture<>();
    final CompletableFuture<Void> restoredFlush = new CompletableFuture<>();
    final CountDownLatch oldScheduled = new CountDownLatch(1);
    final CountDownLatch replacementScheduled = new CountDownLatch(1);
    final CountDownLatch restoredScheduled = new CountDownLatch(1);
    final AtomicInteger flushCount = new AtomicInteger();
    final StateMachine.DataApi data = new StateMachine.DataApi() {
      @Override
      public CompletableFuture<Void> flush(long index) {
        if (index != 1) {
          return CompletableFuture.completedFuture(null);
        }
        switch (flushCount.incrementAndGet()) {
          case 1:
            oldScheduled.countDown();
            return oldFlush;
          case 2:
            replacementScheduled.countDown();
            return replacementFlush;
          default:
            restoredScheduled.countDown();
            return restoredFlush;
        }
      }
    };
    final StateMachine stateMachine = new BaseStateMachine() {
      @Override
      public DataApi data() {
        return data;
      }
    };
    final RaftGroupMemberId memberId = RaftGroupMemberId.valueOf(RaftPeerId.valueOf("s0"), RaftGroupId.randomId());
    try (SegmentedRaftLog log = newLog(directory, memberId, new RaftProperties(), null)) {
      log.open(RaftLog.INVALID_LOG_INDEX, null);
      log.append(Collections.singletonList(entry(1, 0))).forEach(CompletableFuture::join);
    }
    final CountDownLatch blocked = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    CodeInjectionForTesting.put(SegmentedRaftLogWorker.RUN_WORKER, (local, remote, args) -> {
      blocked.countDown();
      try {
        Assertions.assertTrue(release.await(10, TimeUnit.SECONDS));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
      return true;
    });
    try (SegmentedRaftLog log = newLog(directory, memberId, properties, stateMachine)) {
      try {
        log.open(RaftLog.INVALID_LOG_INDEX, null);
        Assertions.assertTrue(blocked.await(10, TimeUnit.SECONDS));
        if (!queueWrites) {
          release.countDown();
        }
        log.append(Collections.singletonList(entry(2, 1)));
        if (!queueWrites) {
          Assertions.assertTrue(oldScheduled.await(10, TimeUnit.SECONDS));
        }
        log.append(Collections.singletonList(entry(3, 1)));
        if (!queueWrites) {
          Assertions.assertTrue(replacementScheduled.await(10, TimeUnit.SECONDS));
        }
        log.append(Collections.singletonList(entry(2, 1)));
        // With queued writes, both truncations precede execution of the first matching write.
        release.countDown();
        Assertions.assertTrue(restoredScheduled.await(10, TimeUnit.SECONDS));
        // Truncation closed the old file and waited for its file-force future, so this runs its callback.
        oldFlush.complete(null);
        JavaUtils.attempt(() -> Assertions.assertEquals(1, log.getFlushIndex()),
            100, TimeDuration.valueOf(100, TimeUnit.MILLISECONDS), "old flush callback completed", LOG);
        Assertions.assertFalse(log.updateCommitIndex(TermIndex.valueOf(2, 1)),
            "an old callback must not certify a later restoration of the same term/index");
        Assertions.assertEquals(-1, log.getLastCommittedIndex());
        restoredFlush.complete(null);
        JavaUtils.attempt(() -> Assertions.assertTrue(log.updateCommitIndex(TermIndex.valueOf(2, 1))),
            100, TimeDuration.valueOf(100, TimeUnit.MILLISECONDS), "current restoration flushed", LOG);
      } finally {
        release.countDown();
        oldFlush.complete(null);
        replacementFlush.complete(null);
        restoredFlush.complete(null);
      }
    } finally {
      release.countDown();
      CodeInjectionForTesting.remove(SegmentedRaftLogWorker.RUN_WORKER);
    }
  }

  private static SegmentedRaftLog newLog(File directory, RaftGroupMemberId memberId,
      RaftProperties properties, StateMachine stateMachine) throws Exception {
    final RaftStorage storage = RaftStorageTestUtils.newRaftStorage(directory);
    return SegmentedRaftLog.newBuilder().setMemberId(memberId).setStorage(storage).setStateMachine(stateMachine)
        .setProperties(properties).build();
  }

  private static LogEntryProto entry(long term, long index) {
    return LogEntryProto.newBuilder().setTerm(term).setIndex(index).build();
  }
}
