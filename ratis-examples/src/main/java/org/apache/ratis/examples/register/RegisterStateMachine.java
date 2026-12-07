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
package org.apache.ratis.examples.register;

import org.apache.ratis.io.MD5Hash;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.protocol.RaftClientRequest;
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
import org.apache.ratis.thirdparty.com.google.gson.JsonElement;
import org.apache.ratis.thirdparty.com.google.gson.JsonObject;
import org.apache.ratis.thirdparty.com.google.gson.JsonParser;
import org.apache.ratis.util.AtomicFileOutputStream;
import org.apache.ratis.util.JavaUtils;
import org.apache.ratis.util.MD5FileUtil;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

/** Independent string registers with atomic per-key version checks and durable snapshots. */
public class RegisterStateMachine extends BaseStateMachine {
  private static final Gson GSON = new Gson();

  public static final class Request {
    private final String function;
    private final String key;
    private final String value;
    private final Long version;

    private Request(String function, String key, String value, Long version) {
      this.function = function;
      this.key = validateString(key, "key");
      this.value = value;
      this.version = version;
      if (key.isEmpty()) {
        throw new IllegalArgumentException("Register key must not be empty");
      }
    }

    public static Request get(String key) {
      return new Request("get", key, null, null);
    }

    public static Request put(String key, String value) {
      return new Request("put", key, validateString(value, "value"), null);
    }

    public static Request cas(String key, String value, long version) {
      if (version < 0) {
        throw new IllegalArgumentException("Register version must be nonnegative");
      }
      return new Request("cas", key, validateString(value, "value"), version);
    }

    public String getFunction() {
      return function;
    }

    public Message toMessage() {
      return Message.valueOf(GSON.toJson(this));
    }

    static Request parse(Message message) {
      try {
        if (!message.getContent().isValidUtf8()) {
          throw new IllegalArgumentException("Register request is not UTF-8");
        }
        final JsonObject json = JsonParser.parseString(message.getContent().toStringUtf8()).getAsJsonObject();
        final String function = getString(json, "function");
        final String key = getString(json, "key");
        switch (function) {
        case "get":
          if (json.size() == 2) {
            return get(key);
          }
          break;
        case "put":
          if (json.size() == 3) {
            return put(key, getString(json, "value"));
          }
          break;
        case "cas":
          final JsonElement version = json.get("version");
          if (json.size() == 4 && version != null && version.isJsonPrimitive()
              && version.getAsJsonPrimitive().isNumber()) {
            return cas(key, getString(json, "value"), version.getAsBigDecimal().longValueExact());
          }
          break;
        default:
          break;
        }
        throw new IllegalArgumentException("Invalid register request fields");
      } catch (RuntimeException e) {
        throw new IllegalArgumentException("Malformed register request", e);
      }
    }

    private static String validateString(String value, String field) {
      Objects.requireNonNull(value, field);
      if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
        throw new IllegalArgumentException("Register " + field + " must contain well-formed Unicode");
      }
      return value;
    }

    private static String getString(JsonObject json, String field) {
      final JsonElement value = json.get(field);
      if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
        throw new IllegalArgumentException("Register request requires string " + field);
      }
      return value.getAsString();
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

  /** Immutable state stored for each register key. */
  private static final class RegisterState {
    private static final RegisterState INITIAL_STATE = new RegisterState("", 0);

    private final String value;
    private final long version;

    private RegisterState(String value, long version) {
      this.value = value;
      this.version = version;
    }
  }

  private final SimpleStateMachineStorage storage = new SimpleStateMachineStorage();
  private final Map<String, RegisterState> registers = new TreeMap<>();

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
      final long size = Files.size(file.toPath());
      try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file.toPath())))) {
        final int count = in.readInt();
        if (count < 0) {
          throw new IOException("Invalid register snapshot size");
        }
        for (int i = 0; i < count; i++) {
          final String key = readString(in, size);
          final String value = readString(in, size);
          final long version = in.readLong();
          if (key.isEmpty() || version <= 0 || registers.put(key, new RegisterState(value, version)) != null) {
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
  public TransactionContext startTransaction(RaftClientRequest request) throws IOException {
    final TransactionContext transaction = super.startTransaction(request);
    try {
      if ("get".equals(Request.parse(request.getMessage()).function)) {
        throw new IllegalArgumentException("Get must use query");
      }
    } catch (RuntimeException e) {
      transaction.setException(e);
    }
    return transaction;
  }

  @Override
  public synchronized CompletableFuture<Message> applyTransaction(TransactionContext transaction) {
    final Request request = Request.parse(
        Message.valueOf(transaction.getLogEntry().getStateMachineLogEntry().getLogData()));
    if ("get".equals(request.function)) {
      throw new IllegalArgumentException("Get must use query");
    }
    final RegisterState current = registers.getOrDefault(request.key, RegisterState.INITIAL_STATE);
    final boolean success = request.version == null || request.version == current.version;
    final RegisterState result = success? new RegisterState(request.value, Math.addExact(current.version, 1)) : current;
    updateLastAppliedTermIndex(TermIndex.valueOf(transaction.getLogEntry()));
    if (success) {
      registers.put(request.key, result);
    }
    final Reply reply = new Reply(result.value, result.version, success);
    return CompletableFuture.completedFuture(reply.toMessage());
  }

  @Override
  public synchronized CompletableFuture<Message> query(Message message) {
    try {
      final Request request = Request.parse(message);
      if (!"get".equals(request.function)) {
        throw new IllegalArgumentException("Only Get can use query");
      }
      final RegisterState current = registers.getOrDefault(request.key, RegisterState.INITIAL_STATE);
      return CompletableFuture.completedFuture(new Reply(current.value, current.version, true).toMessage());
    } catch (RuntimeException e) {
      return JavaUtils.completeExceptionally(e);
    }
  }

  @Override
  public long takeSnapshot() throws IOException {
    final Map<String, RegisterState> copy;
    final TermIndex applied;
    synchronized (this) {
      // RegisterState is immutable, so copying the map preserves the state at this index.
      copy = new TreeMap<>(registers);
      applied = getLastAppliedTermIndex();
    }
    final File file = storage.getSnapshotFile(applied.getTerm(), applied.getIndex());
    try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new AtomicFileOutputStream(file)))) {
      out.writeInt(copy.size());
      for (Map.Entry<String, RegisterState> entry : copy.entrySet()) {
        writeString(out, entry.getKey());
        writeString(out, entry.getValue().value);
        out.writeLong(entry.getValue().version);
      }
    }
    final MD5Hash digest = MD5FileUtil.computeAndSaveMd5ForFile(file);
    storage.updateLatestSnapshot(new SingleFileSnapshotInfo(new FileInfo(file.toPath(), digest), applied));
    return applied.getIndex();
  }

  private static void writeString(DataOutputStream out, String value) throws IOException {
    final byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static String readString(DataInputStream in, long snapshotSize) throws IOException {
    final int length = in.readInt();
    if (length < 0 || length > snapshotSize) {
      throw new IOException("Invalid register snapshot string length");
    }
    final byte[] bytes = new byte[length];
    in.readFully(bytes);
    return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
  }
}
