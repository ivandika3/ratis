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

import org.apache.ratis.proto.RaftProtos.LogEntryProto;
import org.apache.ratis.proto.RaftProtos.RaftPeerRole;
import org.apache.ratis.proto.RaftProtos.StateMachineLogEntryProto;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.statemachine.TransactionContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestRegisterStateMachine {
  private long index;

  private RegisterStateMachine.Reply apply(RegisterStateMachine state, RegisterStateMachine.Request request) {
    final LogEntryProto entry = LogEntryProto.newBuilder().setTerm(1).setIndex(++index)
        .setStateMachineLogEntry(StateMachineLogEntryProto.newBuilder()
            .setLogData(request.toMessage().getContent())).build();
    return RegisterStateMachine.Reply.parse(state.applyTransaction(TransactionContext.newBuilder()
        .setStateMachine(state).setServerRole(RaftPeerRole.FOLLOWER).setLogEntry(entry).build()).join());
  }

  @Test
  public void testABARejectsStaleVersionAndReturnsObservedState() {
    final RegisterStateMachine state = new RegisterStateMachine();
    assertEquals(1, apply(state, RegisterStateMachine.Request.put("x", "A")).getVersion());
    apply(state, RegisterStateMachine.Request.put("x", "B"));
    apply(state, RegisterStateMachine.Request.put("x", "A"));
    final RegisterStateMachine.Reply rejected = apply(state, RegisterStateMachine.Request.cas("x", "C", 1));
    assertFalse(rejected.isSuccess());
    assertEquals("A", rejected.getValue());
    assertEquals(3, rejected.getVersion());
    final RegisterStateMachine.Reply accepted = apply(state, RegisterStateMachine.Request.cas("x", "C", 3));
    assertTrue(accepted.isSuccess());
    assertEquals("C", accepted.getValue());
    assertEquals(4, accepted.getVersion());
    final RegisterStateMachine.Reply other = RegisterStateMachine.Reply.parse(
        state.query(RegisterStateMachine.Request.get("y").toMessage()).join());
    assertEquals("", other.getValue());
    assertEquals(0, other.getVersion());
  }

  @Test
  public void testMalformedSuccessfulPayloadIsRejected() {
    for (String payload : new String[]{"{}", "{\"value\":\"A\",\"version\":1}",
        "{\"value\":\"A\",\"version\":1,\"success\":\"true\"}",
        "{\"value\":\"A\",\"version\":-1,\"success\":true}"}) {
      assertThrows(IllegalArgumentException.class, () -> RegisterStateMachine.Reply.parse(Message.valueOf(payload)));
    }
  }
}
