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
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.util.ResourceSemaphore;

import java.util.concurrent.CompletableFuture;

/** A completed query retained until its read index has been published. */
final class PendingRead<REPLY> {
  static class Limits extends ResourceSemaphore.Group {
    Limits(RaftProperties properties) {
      super(RaftServerConfigKeys.Read.ReadIndex.Pending.elementLimit(properties),
          RaftServerConfigKeys.Read.ReadIndex.Pending.byteLimit(properties).getSizeInt());
    }

    void release(int size) {
      super.release(1, size);
    }
  }

  private final Limits limits;
  private final int size;
  private final CompletableFuture<REPLY> future = new CompletableFuture<>();
  private REPLY reply;
  private boolean completed;

  PendingRead(REPLY reply, int size, Limits limits) throws ReadIndexException {
    if (limits.tryAcquire(1, size) != ResourceSemaphore.Group.SUCCESS) {
      throw new ReadIndexException("Pending read result limit exceeded");
    }
    this.reply = reply;
    this.size = size;
    this.limits = limits;
    future.whenComplete((r, e) -> {
      if (future.isCancelled()) {
        complete(e);
      }
    });
  }

  CompletableFuture<REPLY> getFuture() {
    return future;
  }

  void complete(Throwable exception) {
    final REPLY result;
    synchronized (this) {
      if (completed) {
        return;
      }
      completed = true;
      result = reply;
      reply = null;
      limits.release(size);
    }
    if (exception == null) {
      future.complete(result);
    } else {
      future.completeExceptionally(exception);
    }
  }
}
