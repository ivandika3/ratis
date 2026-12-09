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

import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.protocol.exceptions.ReadIndexException;
import org.apache.ratis.server.RaftServerConfigKeys.Read.ReadIndex.Pending;
import org.apache.ratis.util.SizeInBytes;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

public class TestPendingRead {
  @Test
  public void testSharedLimitsAndRelease() throws Exception {
    final RaftProperties properties = new RaftProperties();
    Pending.setElementLimit(properties, 2);
    Pending.setByteLimit(properties, SizeInBytes.valueOf(10));
    final PendingRead.Limits limits = new PendingRead.Limits(properties);
    final PendingRead<String> first = new PendingRead<>("first", 7, limits);
    assertThrows(ReadIndexException.class, () -> new PendingRead<>("too large", 4, limits));
    final PendingRead<String> second = new PendingRead<>("second", 3, limits);
    assertThrows(ReadIndexException.class, () -> new PendingRead<>("too many", 0, limits));
    first.complete(null);
    assertEquals("first", first.getFuture().join());
    final PendingRead<String> third = new PendingRead<>("third", 7, limits);
    second.complete(new ReadIndexException("leadership changed"));
    assertTrue(second.getFuture().isCompletedExceptionally());
    third.complete(null);
    third.complete(null);
    final PendingRead<String> all = new PendingRead<>("all", 10, limits);
    all.complete(null);
  }

  @Test
  public void testCancellationReleasesResult() throws Exception {
    final RaftProperties properties = new RaftProperties();
    Pending.setElementLimit(properties, 1);
    Pending.setByteLimit(properties, SizeInBytes.valueOf(1));
    final PendingRead.Limits limits = new PendingRead.Limits(properties);
    final PendingRead<Object> read = new PendingRead<>(new Object(), 1, limits);
    final CompletableFuture<Object> future = read.getFuture();
    future.cancel(false);
    final Field reply = PendingRead.class.getDeclaredField("reply");
    reply.setAccessible(true);
    assertNull(reply.get(read));
    new PendingRead<>(new Object(), 1, limits).complete(null);
  }
}
