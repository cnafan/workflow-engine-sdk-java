/*
 * Copyright (c) 2026 Huawei Technologies Co., Ltd.
 * All Rights Reserved.
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 *    Licensed under the Apache License, Version 2.0 (the "License"); you may
 *    not use this file except in compliance with the License. You may obtain
 *    a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *    WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *    License for the specific language governing permissions and limitations
 *    under the License.
 */
package dev.openan.workflow.engine.examples.testsupport;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.EventQueueItem;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.TextPart;

/**
 * Test seam for driving {@code AgentExecutor.execute} without an embedded server: a recording
 * event queue backing a real {@link AgentEmitter}, plus request-context builders carrying
 * metadata the way the A2A-T transport does.
 */
public final class ExecutorTestHarness {

  /** Records every event an executor emits, in emission order. */
  public static final class RecordingEventQueue extends EventQueue {
    private final List<Event> events = new CopyOnWriteArrayList<>();

    public List<Event> events() {
      return events;
    }

    @Override
    public void awaitQueuePollerStart() {}

    @Override
    public void signalQueuePollerStarted() {}

    @Override
    public void enqueueItem(EventQueueItem item) {
      if (item != null && item.getEvent() != null) {
        events.add(item.getEvent());
      }
    }

    @Override
    public EventQueue tap() {
      return this;
    }

    @Override
    public EventQueueItem dequeueEventItem(int waiting) {
      return null;
    }

    @Override
    public int size() {
      return events.size();
    }

    @Override
    public void close() {
      doClose();
    }

    @Override
    public void close(boolean requeue) {
      doClose();
    }

    @Override
    public void close(boolean requeue, boolean notify) {
      doClose();
    }
  }

  public static RequestContext.Builder contextBuilder(String taskId, String contextId) {
    return new RequestContext.Builder().setTaskId(taskId).setContextId(contextId);
  }

  public static RequestContext.Builder contextBuilder() {
    return contextBuilder("task-harness-1", "ctx-harness-1");
  }

  /** Builds a request context whose message carries the given metadata (as sent by the transport). */
  public static RequestContext contextWithMetadata(String taskId, Map<String, Object> metadata)
      throws Exception {
    return contextBuilder(taskId, "ctx-harness-1")
        .setParams(
            MessageSendParams.builder().message(messageWithMetadata(taskId, metadata)).build())
        .build();
  }

  public static RequestContext contextWithMetadata(Map<String, Object> metadata) throws Exception {
    return contextWithMetadata("task-harness-1", metadata);
  }

  public static Message messageWithMetadata(String taskId, Map<String, Object> metadata) {
    return Message.builder()
        .messageId(UUID.randomUUID().toString())
        .contextId("ctx-harness-1")
        .taskId(taskId)
        .role(Message.Role.ROLE_USER)
        .parts(List.of(new TextPart("executor harness payload")))
        .metadata(metadata)
        .build();
  }

  /** A real emitter whose events land in the given recording queue. */
  public static AgentEmitter emitter(RequestContext context, RecordingEventQueue queue) {
    return new AgentEmitter(context, queue);
  }

  private ExecutorTestHarness() {}
}
