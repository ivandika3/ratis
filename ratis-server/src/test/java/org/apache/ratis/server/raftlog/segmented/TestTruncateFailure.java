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
import org.apache.ratis.server.raftlog.LogProtoUtils;
import org.apache.ratis.server.raftlog.RaftLog;
import org.apache.ratis.server.storage.RaftStorage;
import org.apache.ratis.server.storage.RaftStorageTestUtils;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

public class TestTruncateFailure extends BaseTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  public void failedTruncationCannotRestoreOldFlushIndex(boolean missing, @TempDir File directory)
      throws Exception {
    final RaftStorage storage = RaftStorageTestUtils.newRaftStorage(directory);
    try (SegmentedRaftLog log = SegmentedRaftLog.newBuilder()
        .setMemberId(RaftGroupMemberId.valueOf(RaftPeerId.valueOf("s0"), RaftGroupId.randomId()))
        .setStorage(storage)
        .setProperties(new RaftProperties())
        .build()) {
      log.open(RaftLog.INVALID_LOG_INDEX, null);
      log.appendEntry(LogProtoUtils.toLogEntryProto(0, 1, 0)).get(5, TimeUnit.SECONDS);
      log.appendEntry(LogProtoUtils.toLogEntryProto(0, 1, 1)).get(5, TimeUnit.SECONDS);
      // Roll the segment so that the failure does not depend on renaming an open file or changing permissions.
      log.appendEntry(LogProtoUtils.toLogEntryProto(0, 2, 2)).get(5, TimeUnit.SECONDS);
      Assertions.assertEquals(2, log.getFlushIndex());
      final Path segment = LogSegmentStartEnd.valueOf(0, 1L).getFile(storage).toPath();
      Files.move(segment, segment.resolveSibling("saved-segment"));
      if (!missing) {
        Files.createDirectory(segment);
      }

      final CompletableFuture<Long> truncate = log.append(
          Collections.singletonList(LogProtoUtils.toLogEntryProto(0, 3, 1))).get(0);
      final ExecutionException failure = Assertions.assertThrows(ExecutionException.class,
          () -> truncate.get(5, TimeUnit.SECONDS));
      Assertions.assertInstanceOf(IOException.class, failure.getCause());
      Assertions.assertEquals(0, log.getFlushIndex(), "Only the retained prefix may be reported as durable");
      Assertions.assertEquals(3, log.getTermIndex(1).getTerm());
      log.updateCommitIndex(1, 3, false);
      Assertions.assertEquals(0, log.getLastCommittedIndex(), "A heartbeat must not commit the removed suffix");
    }
  }
}
