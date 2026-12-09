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
import org.apache.ratis.ReadOnlyRequestTests.CounterStateMachine;
import org.apache.ratis.client.RaftClient;
import org.apache.ratis.client.RaftClientConfigKeys;
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.grpc.MiniRaftClusterWithGrpc;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.protocol.RaftClientReply;
import org.apache.ratis.protocol.RaftPeerId;
import org.apache.ratis.protocol.exceptions.ReadIndexException;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.server.RaftServerConfigKeys.Read.ReadIndex.Type;
import org.apache.ratis.statemachine.TransactionContext;
import org.apache.ratis.util.JavaUtils;
import org.apache.ratis.util.SizeInBytes;
import org.apache.ratis.util.TimeDuration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.Field;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.apache.ratis.ReadOnlyRequestTests.INCREMENT;
import static org.apache.ratis.ReadOnlyRequestTests.QUERY;
import static org.apache.ratis.ReadOnlyRequestTests.assertReplyExact;
import static org.apache.ratis.server.RaftServerConfigKeys.Read.Option.LINEARIZABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestPendingReadPublicationWithGrpc extends BaseTest implements MiniRaftClusterWithGrpc.FactoryGet {
  private final RaftProperties properties = new RaftProperties();

  enum Completion {
    TIMEOUT,
    CANCEL,
    TERM_CHANGE,
    SHUTDOWN,
    SUCCESS
  }

  @Override
  public RaftProperties getProperties() {
    return properties;
  }

  @ParameterizedTest
  @CsvSource({"TIMEOUT, 1, 2", "CANCEL, 2, 1", "TERM_CHANGE, 1, 2", "SHUTDOWN, 2, 1", "SUCCESS, 2, 1"})
  public void testPublicationReleasesPendingRead(Completion completion, int elementLimit, int byteLimit)
      throws Exception {
    setStateMachine(BlockingStateMachine.class);
    RaftServerConfigKeys.Read.setOption(properties, LINEARIZABLE);
    RaftServerConfigKeys.Read.setLeaderLeaseEnabled(properties, false);
    RaftServerConfigKeys.Read.setTimeout(properties,
        TimeDuration.valueOf(completion == Completion.TIMEOUT ? 5 : 30, TimeUnit.SECONDS));
    RaftServerConfigKeys.Rpc.setRequestTimeout(properties, TimeDuration.valueOf(30, TimeUnit.SECONDS));
    RaftServerConfigKeys.Read.ReadIndex.setType(properties, Type.APPLIED_INDEX);
    RaftServerConfigKeys.Read.ReadIndex.Pending.setElementLimit(properties, elementLimit);
    RaftServerConfigKeys.Read.ReadIndex.Pending.setByteLimit(properties, SizeInBytes.valueOf(byteLimit));
    RaftServerConfigKeys.Log.setLogMetadataEnabled(properties, true);
    RaftClientConfigKeys.Async.Experimental.setSendDummyRequest(properties, true);

    runWithNewCluster(3, cluster -> {
      final RaftServer.Division leader = RaftTestUtil.waitForLeader(cluster);
      final BlockingStateMachine stateMachine = (BlockingStateMachine)leader.getStateMachine();
      final RaftServer.Division follower = cluster.getFollowers().get(0);
      final RaftPeerId followerId = follower.getId();
      final CompletableFuture<Void> applyGate = new CompletableFuture<>();
      try (RaftClient writer = cluster.createClient(leader.getId())) {
        assertEquals("0", leader.readOnlyAsync(QUERY).get(10, TimeUnit.SECONDS).getContent().toStringUtf8());
        assertEquals("0", follower.readOnlyAsync(QUERY).get(10, TimeUnit.SECONDS).getContent().toStringUtf8());
        stateMachine.applyGate = applyGate;
        try {
          final CompletableFuture<RaftClientReply> write = writer.async().send(INCREMENT);
          final long writeIndex = stateMachine.applyEntered.get(10, TimeUnit.SECONDS);
          final long metadataIndex = writeIndex + 1;
          JavaUtils.attempt(() -> assertTrue(follower.getRaftLog().getFlushIndex() >= metadataIndex),
              100, HUNDRED_MILLIS, "follower persisted metadata", LOG);
          assertTrue(follower.getRaftLog().get(metadataIndex).hasMetadataEntry());
          assertTrue(follower.getRaftLog().get(metadataIndex).getMetadataEntry().getCommitIndex() >= writeIndex);

          // The recovered commit index lets the follower apply the write before the leader applies it.
          final RaftServerImpl restarted = (RaftServerImpl)cluster.restartServer(followerId, false);
          JavaUtils.attempt(() -> assertEquals(1, ((CounterStateMachine)restarted.getStateMachine()).getCount()),
              100, HUNDRED_MILLIS, "follower applied recovered commit index", LOG);
          JavaUtils.attempt(() -> assertEquals(leader.getId(), restarted.getInfo().getLeaderId()),
              100, HUNDRED_MILLIS, "follower learned leader", LOG);
          assertEquals(leader.getId(), RaftTestUtil.waitForLeader(cluster).getId());

          // Use the public Division API so cancellation must propagate through its composed futures.
          final CompletableFuture<Message> read = restarted.readOnlyAsync(QUERY);
          final Set<PendingRead<?>> pendingReads = getPendingReads(restarted.getReadRequestHandler());
          JavaUtils.attempt(() -> assertEquals(1, pendingReads.size()),
              100, HUNDRED_MILLIS, "follower retained completed query", LOG);
          final PendingRead<?> pending = pendingReads.iterator().next();
          assertEquals("1", ((Message)getReply(pending)).getContent().toStringUtf8());
          assertFalse(read.isDone());
          assertFalse(pending.getFuture().isDone());
          assertEquals(0, stateMachine.getCount());
          assertFalse(write.isDone());

          // The other resource has room, so this exercises the selected element or byte bound.
          final CompletableFuture<Message> rejected = restarted.readOnlyAsync(QUERY);
          final ReadIndexException limitException = assertReadIndexException(rejected);
          assertTrue(limitException.getMessage().contains("limit exceeded"), limitException::toString);
          assertEquals(1, pendingReads.size());

          switch (completion) {
            case CANCEL:
              assertTrue(read.cancel(false));
              assertTrue(read.isCancelled());
              break;
            case TERM_CHANGE:
              restarted.changeToFollowerAndPersistMetadata(restarted.getInfo().getCurrentTerm() + 1,
                  false, "test pending read term change").get(10, TimeUnit.SECONDS);
              assertReadIndexException(read);
              break;
            case TIMEOUT:
              assertTrue(assertReadIndexException(read).getMessage().contains("timeout publishing"));
              break;
            case SHUTDOWN:
              cluster.killServer(followerId);
              assertTrue(assertReadIndexException(read).getMessage().contains("closing"));
              break;
            case SUCCESS:
              applyGate.complete(null);
              assertEquals("1", read.get(10, TimeUnit.SECONDS).getContent().toStringUtf8());
              break;
            default:
              throw new AssertionError(completion);
          }

          JavaUtils.attempt(() -> assertTrue(pendingReads.isEmpty()),
              100, HUNDRED_MILLIS, "pending publication removed", LOG);
          assertTrue(pending.getFuture().isDone());
          assertNull(getReply(pending), "Cleanup must clear the retained query result without relying on GC");
          final PendingRead.Limits limits = restarted.getRaftServer().getPendingReadLimits();
          assertBudgetAvailable(limits);

          // Complete the outstanding leader RPC after cleanup; it must not release the same budget twice.
          applyGate.complete(null);
          if (completion != Completion.TERM_CHANGE && completion != Completion.SHUTDOWN) {
            assertReplyExact(1, write.get(10, TimeUnit.SECONDS));
            assertEquals("1", restarted.readOnlyAsync(QUERY).get(10, TimeUnit.SECONDS).getContent().toStringUtf8());
          }
          assertBudgetAvailable(limits);
        } finally {
          applyGate.complete(null);
        }
      }
    });
  }

  private static ReadIndexException assertReadIndexException(CompletableFuture<?> future) {
    final ExecutionException exception = assertThrows(ExecutionException.class, () -> future.get(15, TimeUnit.SECONDS));
    return assertInstanceOf(ReadIndexException.class, JavaUtils.unwrapCompletionException(exception.getCause()));
  }

  private static void assertBudgetAvailable(PendingRead.Limits limits) throws ReadIndexException {
    final PendingRead<Message> admitted = new PendingRead<>(QUERY, 1, limits);
    admitted.complete(null);
    assertTrue(admitted.getFuture().isDone());
  }

  @SuppressWarnings("unchecked")
  private static Set<PendingRead<?>> getPendingReads(ReadRequestHandler handler) throws ReflectiveOperationException {
    final Field field = ReadRequestHandler.class.getDeclaredField("pendingReads");
    field.setAccessible(true);
    return (Set<PendingRead<?>>)field.get(handler);
  }

  private static Object getReply(PendingRead<?> pending) throws ReflectiveOperationException {
    final Field field = PendingRead.class.getDeclaredField("reply");
    field.setAccessible(true);
    return field.get(pending);
  }

  public static class BlockingStateMachine extends CounterStateMachine {
    private final CompletableFuture<Long> applyEntered = new CompletableFuture<>();
    private volatile CompletableFuture<Void> applyGate;

    @Override
    public CompletableFuture<Message> applyTransaction(TransactionContext trx) {
      final CompletableFuture<Void> gate = applyGate;
      if (gate != null) {
        applyEntered.complete(trx.getLogEntry().getIndex());
        gate.join();
      }
      return super.applyTransaction(trx);
    }
  }
}
