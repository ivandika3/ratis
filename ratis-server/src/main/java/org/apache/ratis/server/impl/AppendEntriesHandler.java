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
import org.apache.ratis.metrics.Timekeeper;
import org.apache.ratis.proto.RaftProtos.AppendEntriesReplyProto;
import org.apache.ratis.proto.RaftProtos.AppendEntriesReplyProto.AppendResult;
import org.apache.ratis.proto.RaftProtos.AppendEntriesRequestProto;
import org.apache.ratis.proto.RaftProtos.InstallSnapshotResult;
import org.apache.ratis.proto.RaftProtos.LogEntryProto;
import org.apache.ratis.proto.RaftProtos.RaftRpcRequestProto;
import org.apache.ratis.protocol.RaftGroupId;
import org.apache.ratis.protocol.RaftGroupMemberId;
import org.apache.ratis.protocol.RaftPeerId;
import org.apache.ratis.protocol.exceptions.ServerNotReadyException;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.server.protocol.RaftServerProtocol.Op;
import org.apache.ratis.server.protocol.TermIndex;
import org.apache.ratis.server.raftlog.RaftLog;
import org.apache.ratis.statemachine.StateMachine;
import org.apache.ratis.trace.TraceServer;
import org.apache.ratis.util.CodeInjectionForTesting;
import org.apache.ratis.util.IOUtils;
import org.apache.ratis.util.JavaUtils;
import org.apache.ratis.util.LifeCycle;
import org.apache.ratis.util.ProtoUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

import static org.apache.ratis.server.impl.ServerImplUtils.assertEntries;
import static org.apache.ratis.server.impl.ServerImplUtils.assertGroup;
import static org.apache.ratis.server.impl.ServerImplUtils.effectiveCommitIndex;
import static org.apache.ratis.server.impl.ServerProtoUtils.toAppendEntriesReplyProto;
import static org.apache.ratis.server.raftlog.LogProtoUtils.toLogEntryTermIndexString;
import static org.apache.ratis.server.util.ServerStringUtils.toAppendEntriesReplyString;
import static org.apache.ratis.server.util.ServerStringUtils.toAppendEntriesRequestString;

/** Handle appendEntries requests for a {@link RaftServerImpl}. */
class AppendEntriesHandler {
  static final Logger LOG = LoggerFactory.getLogger(AppendEntriesHandler.class);

  private final RaftServerImpl server;
  private final ServerState state;
  private final StateMachine stateMachine;
  private final boolean compose;
  /** Composed calls wait for logical acceptance, never for disk persistence. Guarded by server. */
  private CompletableFuture<Void> appendEntriesFuture = CompletableFuture.completedFuture(null);
  private long appendEntriesTerm = RaftLog.INVALID_LOG_INDEX;

  AppendEntriesHandler(RaftServerImpl server, RaftProperties properties) {
    this.server = server;
    this.state = server.getState();
    this.stateMachine = server.getStateMachine();
    this.compose = RaftServerConfigKeys.Log.appendEntriesComposeEnabled(properties);
  }

  RaftGroupMemberId getMemberId() {
    return state.getMemberId();
  }

  static void logAppendEntries(boolean isHeartbeat, Supplier<String> message) {
    if (isHeartbeat) {
      if (LOG.isTraceEnabled()) {
        LOG.trace("HEARTBEAT: {}", message.get());
      }
    } else {
      if (LOG.isDebugEnabled()) {
        LOG.debug(message.get());
      }
    }
  }

  CompletableFuture<AppendEntriesReplyProto> appendEntriesAsync(AppendEntriesRequestProto r) throws IOException {
    final RaftRpcRequestProto request = r.getServerRequest();
    final TermIndex previous = r.hasPreviousLog()? TermIndex.valueOf(r.getPreviousLog()) : null;
    try {
      final RaftPeerId leaderId = RaftPeerId.valueOf(request.getRequestorId());
      final RaftGroupId leaderGroupId = ProtoUtils.toRaftGroupId(request.getRaftGroupId());
      CodeInjectionForTesting.execute(RaftServerImpl.APPEND_ENTRIES, server.getId(), leaderId, previous, r);

      server.assertLifeCycleState(LifeCycle.States.STARTING_OR_RUNNING);
      assertGroup(getMemberId(), leaderId, leaderGroupId);
      assertEntries(r, previous, state);
      return TraceServer.traceAppendEntriesAsync(() -> appendEntriesAsync(leaderId, request.getCallId(), previous, r),
          r, getMemberId().toString());
    } catch(Exception t) {
      LOG.error("{}: Failed appendEntries* {}", getMemberId(),
          toAppendEntriesRequestString(r, stateMachine::toStateMachineLogEntryString), t);
      throw IOUtils.asIOException(t);
    }
  }

  private CompletableFuture<AppendEntriesReplyProto> appendEntriesAsync(RaftPeerId leaderId, long callId,
      TermIndex previous, AppendEntriesRequestProto proto) throws IOException {
    final boolean isHeartbeat = proto.getEntriesCount() == 0;
    logAppendEntries(isHeartbeat, () -> getMemberId() + ": appendEntries* "
        + toAppendEntriesRequestString(proto, stateMachine::toStateMachineLogEntryString));
    final CompletableFuture<Void> follower;
    final CompletableFuture<Void> previousAppend;
    final CompletableFuture<Void> accepted = new CompletableFuture<>();
    final Optional<FollowerState> followerState;
    synchronized (server) {
      server.assertLifeCycleState(LifeCycle.States.STARTING_OR_RUNNING);
      if (!state.recognizeLeader(Op.APPEND_ENTRIES, leaderId, proto.getLeaderTerm())) {
        return CompletableFuture.completedFuture(reply(leaderId, callId, isHeartbeat,
            AppendResult.NOT_LEADER, state.getNextIndex(), RaftLog.INVALID_LOG_INDEX));
      }
      follower = server.changeToFollowerAndPersistMetadata(proto.getLeaderTerm(), true, Op.APPEND_ENTRIES);
      state.setLeader(leaderId, Op.APPEND_ENTRIES);
      server.startFollowerState(proto.getInitializing());
      followerState = server.updateLastRpcTime(FollowerState.UpdateType.APPEND_START);
      previousAppend = compose && !isHeartbeat && appendEntriesTerm == proto.getLeaderTerm()
          ? appendEntriesFuture : CompletableFuture.completedFuture(null);
      if (compose && !isHeartbeat) {
        appendEntriesFuture = accepted;
        appendEntriesTerm = proto.getLeaderTerm();
      }
    }
    final Timekeeper.Context timer = server.getRaftServerMetrics().getFollowerAppendEntryTimer(isHeartbeat).time();
    final CompletableFuture<Void> ready = follower.thenCombine(previousAppend, (a, b) -> null);
    final CompletableFuture<AppendEntriesReplyProto> result = compose && !isHeartbeat
        ? ready.thenComposeAsync(v -> appendLog(leaderId, callId, previous, proto, accepted),
            server.getServerExecutor())
        : ready.thenCompose(v -> appendLog(leaderId, callId, previous, proto, accepted));
    return result.whenComplete((r, t) -> {
      // Rejection or transient lifecycle changes must not poison the acceptance chain.
      accepted.complete(null);
      followerState.ifPresent(fs -> fs.updateLastRpcTime(FollowerState.UpdateType.APPEND_COMPLETE));
      timer.stop();
    });
  }

  private AppendEntriesReplyProto reply(RaftPeerId leaderId, long callId, boolean heartbeat,
      AppendResult result, long nextIndex, long matchIndex) {
    return toAppendEntriesReplyProto(leaderId, getMemberId(), state.getCurrentTerm(),
        state.getLog().getLastCommittedIndex(), nextIndex, result, callId, matchIndex,
        heartbeat, state.getLastAppliedIndex());
  }

  /** Accept entries synchronously, or retry after submission capacity becomes available. */
  private CompletableFuture<AppendEntriesReplyProto> appendLog(RaftPeerId leaderId, long callId,
      TermIndex previous, AppendEntriesRequestProto proto, CompletableFuture<Void> accepted) {
    final List<LogEntryProto> entries = proto.getEntriesList();
    final boolean isHeartbeat = entries.isEmpty();
    if (!isHeartbeat) {
      CodeInjectionForTesting.execute(RaftServerImpl.APPEND_ENTRIES_BEFORE_APPEND_LOG,
          server.getId(), null, entries);
    }
    final CompletableFuture<Void> persisted;
    synchronized (server) {
      try {
        server.assertLifeCycleState(LifeCycle.States.STARTING_OR_RUNNING);
        if (state.getCurrentTerm() != proto.getLeaderTerm()) {
          return CompletableFuture.completedFuture(reply(leaderId, callId, isHeartbeat,
              AppendResult.NOT_LEADER, state.getNextIndex(), RaftLog.INVALID_LOG_INDEX));
        }
        final long nextIndex = checkInconsistentAppendEntries(previous, entries);
        if (nextIndex > RaftLog.INVALID_LOG_INDEX) {
          return CompletableFuture.completedFuture(reply(leaderId, callId, isHeartbeat,
              AppendResult.INCONSISTENCY, nextIndex, RaftLog.INVALID_LOG_INDEX));
        }
        if (isHeartbeat) {
          persisted = CompletableFuture.completedFuture(null);
        } else {
          final RaftLog.AppendResult append = state.getLog().tryAppend(entries, suffix -> {
            try {
              state.updateConfiguration(suffix);
            } catch (IOException e) {
              throw new CompletionException(e);
            }
          });
          if (!append.isAccepted()) {
            // The notification grants no reservation: revalidate and try again under the monitor.
            return append.getAvailableFuture().thenComposeAsync(
                v -> appendLog(leaderId, callId, previous, proto, accepted), server.getServerExecutor());
          }
          persisted = JavaUtils.allOf(append.getFutures());
        }
        accepted.complete(null);
      } catch (ServerNotReadyException e) {
        return JavaUtils.completeExceptionally(e);
      } catch (RuntimeException e) {
        // A callback may fail after an accepted prefix has already changed the cache or configuration.
        server.close(e, false);
        return JavaUtils.completeExceptionally(e);
      }
    }
    server.updateCommitInfoCache(proto.getCommitInfosList());
    CodeInjectionForTesting.execute(RaftServerImpl.LOG_SYNC, server.getId(), null);
    if (!isHeartbeat) {
      final long installedIndex = server.getSnapshotInstallationHandler().getInstalledIndex();
      if (installedIndex >= RaftLog.LEAST_VALID_LOG_INDEX) {
        stateMachine.event().notifySnapshotInstalled(InstallSnapshotResult.SUCCESS, installedIndex, server.getPeer());
      }
    }
    final long commitIndex = effectiveCommitIndex(proto.getLeaderCommit(), previous, entries.size());
    final long matchIndex = isHeartbeat? RaftLog.INVALID_LOG_INDEX: entries.get(entries.size() - 1).getIndex();
    return persisted.thenApplyAsync(v -> {
      synchronized (server) {
        try {
          server.assertLifeCycleState(LifeCycle.States.STARTING_OR_RUNNING);
        } catch (ServerNotReadyException e) {
          throw new CompletionException(e);
        }
        if (state.getCurrentTerm() != proto.getLeaderTerm()) {
          return reply(leaderId, callId, isHeartbeat,
              AppendResult.NOT_LEADER, state.getNextIndex(), RaftLog.INVALID_LOG_INDEX);
        }
        final TermIndex confirmed = isHeartbeat? previous : TermIndex.valueOf(entries.get(entries.size() - 1));
        if (confirmed != null && !state.containsTermIndex(confirmed)) {
          return reply(leaderId, callId, isHeartbeat, AppendResult.INCONSISTENCY,
              Math.min(state.getNextIndex(), confirmed.getIndex()), RaftLog.INVALID_LOG_INDEX);
        }
        if (state.updateCommitIndex(commitIndex, proto.getLeaderTerm(), false)) {
          server.updateCommitInfoCache();
        }
        final AppendEntriesReplyProto response = reply(leaderId, callId, isHeartbeat,
            AppendResult.SUCCESS, isHeartbeat? state.getNextIndex() : matchIndex + 1, matchIndex);
        logAppendEntries(isHeartbeat, () -> getMemberId() + ": appendEntries* reply "
            + toAppendEntriesReplyString(response));
        return response;
      }
    }, server.getServerExecutor()).whenComplete((r, t) -> {
      if (t != null) {
        LOG.warn("{}: appendEntries* failed: {}", getMemberId(), toLogEntryTermIndexString(entries), t);
      }
    });
  }

  private long checkInconsistentAppendEntries(TermIndex previous, List<LogEntryProto> entries) {
    // Check if a snapshot installation through state machine is in progress.
    final long installSnapshot = server.getSnapshotInstallationHandler().getInProgressInstallSnapshotIndex();
    if (installSnapshot != RaftLog.INVALID_LOG_INDEX) {
      LOG.info("{}: Failed appendEntries as snapshot ({}) installation is in progress", getMemberId(), installSnapshot);
      return state.getNextIndex();
    }

    // Check that the first log entry is greater than the snapshot index in the latest snapshot and follower's last
    // committed index. If not, reply to the leader the new next index.
    if (entries != null && !entries.isEmpty()) {
      final long firstEntryIndex = entries.get(0).getIndex();
      final long snapshotIndex = state.getSnapshotIndex();
      final long commitIndex =  state.getLog().getLastCommittedIndex();
      final long nextIndex = Math.max(snapshotIndex, commitIndex);
      if (nextIndex > RaftLog.INVALID_LOG_INDEX && nextIndex >= firstEntryIndex) {
        LOG.info("{}: Failed appendEntries as the first entry (index {})" +
                " already exists (snapshotIndex: {}, commitIndex: {})",
            getMemberId(), firstEntryIndex, snapshotIndex, commitIndex);
        return nextIndex + 1;
      }
    }

    // Check if "previous" is contained in current state.
    if (previous != null
        && !state.containsTermIndex(previous)) {
      final long replyNextIndex = Math.min(state.getNextIndex(), previous.getIndex());
      LOG.info("{}: Failed appendEntries, previous log entry {} not found", getMemberId(), previous);
      return replyNextIndex;
    }

    return RaftLog.INVALID_LOG_INDEX;
  }
}
