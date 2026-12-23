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
import org.apache.ratis.protocol.RaftGroupId;
import org.apache.ratis.protocol.RaftGroupMemberId;
import org.apache.ratis.protocol.RaftPeerId;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.server.raftlog.LogProtoUtils;
import org.apache.ratis.server.raftlog.RaftLog;
import org.apache.ratis.server.storage.RaftStorageTestUtils;
import org.apache.ratis.statemachine.impl.BaseStateMachine;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

public class TestAsyncFlushFailure extends BaseTest {
  @Test
  @Timeout(30)
  public void failedFlushInitiatesShutdownOnlyOnce(@TempDir File directory) throws Exception {
    final RaftProperties properties = new RaftProperties();
    RaftServerConfigKeys.Log.setAsyncFlushEnabled(properties, true);
    RaftServerConfigKeys.Log.StateMachineData.setSync(properties, false);
    RaftServerConfigKeys.Log.setForceSyncNum(properties, 1);
    final CompletableFuture<Void> first = new CompletableFuture<>();
    final CountDownLatch flushing = new CountDownLatch(3);
    final BaseStateMachine stateMachine = new BaseStateMachine() {
      @Override
      public CompletableFuture<Void> flush(long index) {
        flushing.countDown();
        return index == 0 ? first : CompletableFuture.completedFuture(null);
      }
    };
    final RaftServer.Division server = Mockito.mock(RaftServer.Division.class);
    try (SegmentedRaftLog log = SegmentedRaftLog.newBuilder()
        .setMemberId(RaftGroupMemberId.valueOf(RaftPeerId.valueOf("s0"), RaftGroupId.randomId()))
        .setServer(server)
        .setStateMachine(stateMachine)
        .setStorage(RaftStorageTestUtils.newRaftStorage(directory))
        .setProperties(properties)
        .build()) {
      log.open(RaftLog.INVALID_LOG_INDEX, null);
      for (int i = 0; i < 3; i++) {
        log.appendEntry(LogProtoUtils.toLogEntryProto(0, 1, i));
      }
      Assertions.assertTrue(flushing.await(5, TimeUnit.SECONDS));
      final IOException injected = new IOException("First state-machine flush failed");
      first.completeExceptionally(injected);
      // The truncate waits for the complete callback chain, including failures inherited by later flushes.
      final ExecutionException failure = Assertions.assertThrows(ExecutionException.class,
          () -> log.truncate(0).get(5, TimeUnit.SECONDS));
      Assertions.assertSame(injected, failure.getCause());
      Assertions.assertEquals(RaftLog.INVALID_LOG_INDEX, log.getFlushIndex());
      // Thread creation happens synchronously in the callback even if the daemon has not yet started.
      Mockito.verify(server).getThreadGroup();
      Mockito.verify(server, Mockito.timeout(5000)).close();
    }
  }
}
