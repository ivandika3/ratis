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
package org.apache.ratis.robustness;

import org.apache.ratis.io.MD5Hash;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.protocol.RaftGroupId;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.protocol.TermIndex;
import org.apache.ratis.server.storage.FileInfo;
import org.apache.ratis.server.storage.RaftStorage;
import org.apache.ratis.statemachine.TransactionContext;
import org.apache.ratis.statemachine.impl.BaseStateMachine;
import org.apache.ratis.statemachine.impl.SimpleStateMachineStorage;
import org.apache.ratis.statemachine.impl.SingleFileSnapshotInfo;
import org.apache.ratis.thirdparty.com.google.gson.Gson;
import org.apache.ratis.thirdparty.com.google.gson.JsonObject;
import org.apache.ratis.thirdparty.com.google.gson.JsonParser;
import org.apache.ratis.util.AtomicFileOutputStream;
import org.apache.ratis.util.MD5FileUtil;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

/** Test-only independent registers with atomic per-key version checks and durable snapshots. */
public class RegisterStateMachine extends BaseStateMachine {
  private static final Gson GSON = new Gson();

  public static final class Request {
    private final String function;
    private final String key;
    private final String value;
    private final Long version;

    private Request(String function, String key, String value, Long version) {
      this.function = function;
      this.key = Objects.requireNonNull(key, "key");
      this.value = value;
      this.version = version;
      if (key.isEmpty() || !("get".equals(function) || "put".equals(function) || "cas".equals(function))
          || ("get".equals(function) != (value == null)) || ("cas".equals(function) != (version != null))
          || (version != null && version < 0)) {
        throw new IllegalArgumentException("Invalid register request");
      }
    }

    public static Request get(String key) {
      return new Request("get", key, null, null);
    }

    public static Request put(String key, String value) {
      return new Request("put", key, Objects.requireNonNull(value, "value"), null);
    }

    public static Request cas(String key, String value, long version) {
      return new Request("cas", key, Objects.requireNonNull(value, "value"), version);
    }

    public String getFunction() {
      return function;
    }

    public Message toMessage() {
      return Message.valueOf(GSON.toJson(this));
    }

    JsonObject inputJson() {
      final JsonObject input = GSON.toJsonTree(this).getAsJsonObject();
      input.remove("function");
      return input;
    }

    static Request parse(Message message) {
      final Request parsed = GSON.fromJson(message.getContent().toStringUtf8(), Request.class);
      return new Request(parsed.function, parsed.key, parsed.value, parsed.version);
    }
  }

  public static final class Reply {
    private final String value;
    private final long version;
    private final boolean success;

    private Reply(String value, long version, boolean success) {
      this.value = value;
      this.version = version;
      this.success = success;
    }

    public String getValue() {
      return value;
    }

    public long getVersion() {
      return version;
    }

    public boolean isSuccess() {
      return success;
    }

    public Message toMessage() {
      return Message.valueOf(GSON.toJson(this));
    }

    JsonObject toJson() {
      return GSON.toJsonTree(this).getAsJsonObject();
    }

    public static Reply parse(Message message) {
      try {
        final JsonObject json = JsonParser.parseString(message.getContent().toStringUtf8()).getAsJsonObject();
        if (json.size() != 3 || !json.getAsJsonPrimitive("value").isString()
            || !json.getAsJsonPrimitive("version").isNumber() || !json.getAsJsonPrimitive("success").isBoolean()) {
          throw new IllegalArgumentException("Incomplete register reply");
        }
        final long version = json.get("version").getAsBigDecimal().longValueExact();
        if (version < 0) {
          throw new IllegalArgumentException("Negative register version");
        }
        return new Reply(json.get("value").getAsString(), version, json.get("success").getAsBoolean());
      } catch (RuntimeException e) {
        throw new IllegalArgumentException("Malformed register reply: " + message, e);
      }
    }
  }

  private final SimpleStateMachineStorage storage = new SimpleStateMachineStorage();
  private final Map<String, Reply> registers = new TreeMap<>();

  @Override
  public void initialize(RaftServer server, RaftGroupId groupId, RaftStorage raftStorage) throws IOException {
    super.initialize(server, groupId, raftStorage);
    storage.init(raftStorage);
    reinitialize();
  }

  @Override
  public synchronized void reinitialize() throws IOException {
    final SingleFileSnapshotInfo snapshot = storage.loadLatestSnapshot();
    registers.clear();
    if (snapshot != null) {
      final File file = snapshot.getFile().getPath().toFile();
      final MD5Hash digest = snapshot.getFile().getFileDigest();
      if (digest != null) {
        MD5FileUtil.verifySavedMD5(file, digest);
      }
      try (DataInputStream in = new DataInputStream(Files.newInputStream(file.toPath()))) {
        final int count = in.readInt();
        if (count < 0 || count > 10000) {
          throw new IOException("Invalid register snapshot size");
        }
        for (int i = 0; i < count; i++) {
          final String key = in.readUTF();
          final String value = in.readUTF();
          final long version = in.readLong();
          if (key.isEmpty() || version <= 0 || registers.put(key, new Reply(value, version, true)) != null) {
            throw new IOException("Invalid register snapshot entry");
          }
        }
        if (in.read() != -1) {
          throw new IOException("Trailing register snapshot data");
        }
      }
      setLastAppliedTermIndex(snapshot.getTermIndex());
    }
    super.reinitialize();
  }

  @Override
  public SimpleStateMachineStorage getStateMachineStorage() {
    return storage;
  }

  @Override
  public synchronized CompletableFuture<Message> applyTransaction(TransactionContext transaction) {
    final Request request = Request.parse(
        Message.valueOf(transaction.getLogEntry().getStateMachineLogEntry().getLogData()));
    if ("get".equals(request.function)) {
      throw new IllegalArgumentException("Get must use query");
    }
    final Reply current = registers.getOrDefault(request.key, new Reply("", 0, true));
    final boolean success = request.version == null || request.version == current.version;
    final Reply reply = success? new Reply(request.value, Math.addExact(current.version, 1), true)
        : new Reply(current.value, current.version, false);
    if (success) {
      registers.put(request.key, reply);
    }
    updateLastAppliedTermIndex(TermIndex.valueOf(transaction.getLogEntry()));
    return CompletableFuture.completedFuture(reply.toMessage());
  }

  @Override
  public synchronized CompletableFuture<Message> query(Message message) {
    final Request request = Request.parse(message);
    if (!"get".equals(request.function)) {
      throw new IllegalArgumentException("Only Get can use query");
    }
    return CompletableFuture.completedFuture(registers.getOrDefault(request.key, new Reply("", 0, true)).toMessage());
  }

  @Override
  public synchronized long takeSnapshot() throws IOException {
    final TermIndex applied = getLastAppliedTermIndex();
    final File file = storage.getSnapshotFile(applied.getTerm(), applied.getIndex());
    try (DataOutputStream out = new DataOutputStream(new AtomicFileOutputStream(file))) {
      out.writeInt(registers.size());
      for (Map.Entry<String, Reply> entry : registers.entrySet()) {
        out.writeUTF(entry.getKey());
        out.writeUTF(entry.getValue().value);
        out.writeLong(entry.getValue().version);
      }
    }
    final MD5Hash digest = MD5FileUtil.computeAndSaveMd5ForFile(file);
    storage.updateLatestSnapshot(new SingleFileSnapshotInfo(new FileInfo(file.toPath(), digest), applied));
    return applied.getIndex();
  }
}
