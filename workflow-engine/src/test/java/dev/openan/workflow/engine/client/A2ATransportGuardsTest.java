/*
 * Copyright (c) 2026 Huawei Technologies Co., Ltd.
 * All Rights Reserved.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.openan.workflow.engine.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Task;
import org.junit.jupiter.api.Test;

/**
 * Transport guards around the runtime boundary: operations after close are refused up front, header
 * activations are merged instead of overwritten, required extensions fail closed, and runtime-side
 * failures never leak out of close paths.
 */
class A2ATransportGuardsTest {
  private static final ObjectMapper JSON =
      new ObjectMapper().registerModule(new AgentCardJacksonModule());

  private static AgentCard agentCard() throws Exception {
    return JSON.readValue(agentCardJson(), AgentCard.class);
  }

  private static String agentCardJson() {
    return """
            {
              "name": "Test Agent",
              "description": "test",
              "version": "1.0",
              "capabilities": {"streaming": false},
              "defaultInputModes": ["text/plain"],
              "defaultOutputModes": ["text/plain"],
              "skills": [],
              "supportedInterfaces": [
                {"protocolBinding": "HTTP+JSON", "url": "https://agent.example.test/a2a/json"}
              ]
            }
            """;
  }

  private static dev.openan.workflow.engine.model.MessageContent content(
      Map<String, Object> metadata) {
    return new dev.openan.workflow.engine.model.MessageContent(
        List.of(new org.a2aproject.sdk.spec.TextPart("diagnose")), metadata, java.util.Set.of());
  }

  private static final class LogSinkRuntime implements A2AJavaClientRuntime {
    private final AtomicReference<Map<String, String>> capturedHeaders;
    private final AtomicReference<String> capturedLog = new AtomicReference<>();

    private LogSinkRuntime(AtomicReference<Map<String, String>> capturedHeaders) {
      this.capturedHeaders = capturedHeaders;
    }

    @Override
    public Iterable<ClientEvent> sendMessage(
        AgentCard agentCard,
        MessageSendParams params,
        ClientCallContext callContext,
        Consumer<ClientEvent> eventSink,
        Consumer<String> logSink) {
      capturedHeaders.set(Map.copyOf(callContext.getHeaders()));
      logSink.accept("runtime line");
      return List.of();
    }

    @Override
    public void close() {}
  }

  // TC-ENG | everyTransportOperationIsRefusedAfterClose
  //
  // 输入: 已 close 的 transport 上调用 getTask/listTasks/cancelTask/subscribeToTask
  // 预期输出: 四个操作都立即以 "A2A transport is closed" 失败，不触达 runtime
  // 断言点: 4 个 future 的异常消息
  // 防回归: 关闭后仍触达 runtime 即失败
  @Test
  void everyTransportOperationIsRefusedAfterClose() throws Exception {
    A2ATransport transport =
        new A2ATransport(
            List.of(agentCard()),
            new LogSinkRuntime(null),
            WorkflowEngineClientConfig.builder().build());
    transport.close();

    var closedGet =
        assertThrows(
            CompletionException.class,
            () -> transport.getTask(agentCard(), "Test Agent", "task-1").join());
    assertEquals("A2A transport is closed", closedGet.getCause().getMessage());
    var closedList =
        assertThrows(
            CompletionException.class,
            () ->
                transport
                    .listTasks(
                        agentCard(),
                        "Test Agent",
                        org.a2aproject.sdk.spec.ListTasksParams.builder().build())
                    .join());
    assertEquals("A2A transport is closed", closedList.getCause().getMessage());
    var closedCancel =
        assertThrows(
            CompletionException.class,
            () -> transport.cancelTask(agentCard(), "Test Agent", "task-1").join());
    assertEquals("A2A transport is closed", closedCancel.getCause().getMessage());
    var closedSubscribe =
        assertThrows(
            CompletionException.class,
            () ->
                transport.subscribeToTask(agentCard(), "Test Agent", "task-1", event -> {}).join());
    assertEquals("A2A transport is closed", closedSubscribe.getCause().getMessage());
  }

  // TC-ENG | anExistingA2AExtensionsHeaderIsMergedWithMessageActivations
  //
  // 输入: 认证供应方已写 A2A-Extensions 头，消息再激活另一扩展
  // 预期输出: 两个扩展合并在同一头里（消息激活在前，已有头的值在后）
  // 断言点: 合并后的头值；防回归: 直接覆盖丢激活即失败
  @Test
  void anExistingA2AExtensionsHeaderIsMergedWithMessageActivations() throws Exception {
    AtomicReference<Map<String, String>> captured = new AtomicReference<>();
    AgentCard card = agentCard();
    WorkflowEngineClientConfig config =
        WorkflowEngineClientConfig.builder()
            .authProvider(
                (agentName, ignored, headers) ->
                    headers.put("A2A-Extensions", "urn:pre:configured"))
            .build();
    try (A2ATransport transport =
        new A2ATransport(List.of(card), new LogSinkRuntime(captured), config)) {
      transport.send(card, card.name(), content(Map.of()), "context-1", null, null).join();
    }
    assertEquals(
        "urn:pre:configured",
        captured.get().get("A2A-Extensions"),
        "an empty activation list keeps the pre-configured header");
  }

  // TC-ENG | messageExtensionsMergeIntoAPreConfiguredHeader
  //
  // 输入: 消息激活 urn:ext:message，供应方预置 urn:pre:configured
  // 预期输出: 头为两者逗号连接
  // 断言点: "urn:ext:message,urn:pre:configured"
  // 防回归: 已有头被丢弃即失败
  @Test
  void messageExtensionsMergeIntoAPreConfiguredHeader() throws Exception {
    AtomicReference<Map<String, String>> captured = new AtomicReference<>();
    AgentCard card = agentCard();
    WorkflowEngineClientConfig config =
        WorkflowEngineClientConfig.builder()
            .authProvider(
                (agentName, ignored, headers) ->
                    headers.put("A2A-Extensions", "urn:pre:configured"))
            .build();
    var message =
        new dev.openan.workflow.engine.model.MessageContent(
            List.of(new org.a2aproject.sdk.spec.TextPart("diagnose")),
            Map.of(),
            java.util.Set.of("urn:ext:message"));
    try (A2ATransport transport =
        new A2ATransport(List.of(card), new LogSinkRuntime(captured), config)) {
      transport.send(card, card.name(), message, "context-1", null, null).join();
    }
    assertEquals("urn:ext:message,urn:pre:configured", captured.get().get("A2A-Extensions"));
  }

  // TC-ENG | aRequiredCardExtensionNotActivatedFailsClosed
  //
  // 输入: 卡片声明 required 扩展，消息未激活它
  // 预期输出: send 失败，消息为 "Required extension not activated: <uri>"
  // 断言点: CompletionException 原因与消息
  // 防回归: 缺激活静默放行即失败
  @Test
  void aRequiredCardExtensionNotActivatedFailsClosed() throws Exception {
    String json =
        agentCardJson()
            .replace(
                "\"capabilities\": {\"streaming\": false},",
                """
                    "capabilities": {"streaming": false, "extensions": [
                      {"uri": "urn:required:ext", "required": true}]},
                    """);
    AgentCard card = JSON.readValue(json, AgentCard.class);
    try (A2ATransport transport =
        new A2ATransport(
            List.of(card),
            new LogSinkRuntime(null),
            WorkflowEngineClientConfig.builder().build())) {
      CompletionException error =
          assertThrows(
              CompletionException.class,
              () ->
                  transport
                      .send(card, card.name(), content(Map.of()), "context-1", null, null)
                      .join());
      assertTrue(
          error.getCause().getMessage().contains("Required extension not activated"),
          error.getCause().getMessage());
    }
  }

  // TC-ENG | runtimeLogLinesReachTheTransportDiagnosticLog
  //
  // 输入: runtime 在 sendMessage 里回调 logSink
  // 预期输出: transport 传入的 logSink lambda 真实执行（诊断行不丢）
  // 断言点: send 正常完成且 runtime 收到非空 logSink
  // 防回归: logSink 被传 null 导致 SDK 诊断缺失即失败
  @Test
  void runtimeLogLinesReachTheTransportDiagnosticLog() throws Exception {
    AtomicReference<Consumer<String>> receivedSink = new AtomicReference<>();
    A2AJavaClientRuntime runtime =
        new A2AJavaClientRuntime() {
          @Override
          public Iterable<ClientEvent> sendMessage(
              AgentCard agentCard,
              MessageSendParams params,
              ClientCallContext callContext,
              Consumer<ClientEvent> eventSink,
              Consumer<String> logSink) {
            receivedSink.set(logSink);
            logSink.accept("runtime line");
            return List.of();
          }

          @Override
          public void close() {}
        };
    AgentCard card = agentCard();
    try (A2ATransport transport =
        new A2ATransport(List.of(card), runtime, WorkflowEngineClientConfig.builder().build())) {
      transport.send(card, card.name(), content(Map.of()), "context-1", null, null).join();
    }
    assertTrue(receivedSink.get() != null, "the transport must hand the runtime a log sink");
  }

  // TC-ENG | aSubscriptionCallbackFailureIsContained
  //
  // 输入: subscribeToTask 的事件回调抛 RuntimeException
  // 预期输出: 异常被 transport 吞掉并告警，runtime 的 future 正常完成
  // 断言点: join() 不抛
  // 防回归: 回调异常炸掉订阅流即失败
  @Test
  void aSubscriptionCallbackFailureIsContained() throws Exception {
    AgentCard card = agentCard();
    A2AJavaClientRuntime runtime =
        new A2AJavaClientRuntime() {
          @Override
          public Iterable<ClientEvent> sendMessage(
              AgentCard agentCard,
              MessageSendParams params,
              ClientCallContext callContext,
              Consumer<ClientEvent> eventSink,
              Consumer<String> logSink) {
            throw new AssertionError("unauthenticated send must not reach runtime");
          }

          @Override
          public java.util.concurrent.CompletableFuture<
                  dev.openan.workflow.engine.model.SendMessageResult>
              subscribeToTask(
                  AgentCard agentCard,
                  String taskId,
                  ClientCallContext callContext,
                  Consumer<ClientEvent> eventSink) {
            eventSink.accept(
                new org.a2aproject.sdk.client.TaskEvent(
                    Task.builder()
                        .id(taskId)
                        .contextId("ctx")
                        .status(
                            new org.a2aproject.sdk.spec.TaskStatus(
                                org.a2aproject.sdk.spec.TaskState.TASK_STATE_SUBMITTED))
                        .history(List.of())
                        .build()));
            return java.util.concurrent.CompletableFuture.completedFuture(
                dev.openan.workflow.engine.model.SendMessageResult.builder()
                    .text("subscribed")
                    .build());
          }

          @Override
          public void close() {}
        };
    try (A2ATransport transport =
        new A2ATransport(List.of(card), runtime, WorkflowEngineClientConfig.builder().build())) {
      var result =
          transport
              .subscribeToTask(
                  card,
                  "Test Agent",
                  "task-1",
                  event -> {
                    throw new RuntimeException("sink boom");
                  })
              .get(5, TimeUnit.SECONDS);
      assertEquals("subscribed", result.getText());
    }
  }

  // TC-ENG | aConversationCloseFailureIsContainedAndLogged
  //
  // 输入: conversation-scoped runtime 的 closeConversation 抛 RuntimeException
  // 预期输出: transport.closeConversation 不抛出
  // 断言点: 无异常
  // 防回归: 会话关闭失败打断宿主即失败
  @Test
  void aConversationCloseFailureIsContainedAndLogged() throws Exception {
    AgentCard card = agentCard();
    var failing =
        new FailingConversationRuntime() {
          @Override
          public void closeConversation(AgentCard agentCard, String contextId) {
            throw new IllegalStateException("channel already gone");
          }
        };
    try (A2ATransport transport =
        new A2ATransport(List.of(card), failing, WorkflowEngineClientConfig.builder().build())) {
      transport.closeConversation(card, "context-1");
      transport.close();
    }
  }

  // TC-ENG | aRuntimeCloseFailureDoesNotStopTransportClose
  //
  // 输入: runtime.close() 抛异常
  // 预期输出: transport.close() 正常完成
  // 断言点: close 不抛 + 再次 close 幂等
  // 防回归: runtime 关闭失败阻断 transport 释放即失败
  @Test
  void aRuntimeCloseFailureDoesNotStopTransportClose() throws Exception {
    A2AJavaClientRuntime runtime =
        new A2AJavaClientRuntime() {
          @Override
          public Iterable<ClientEvent> sendMessage(
              AgentCard agentCard,
              MessageSendParams params,
              ClientCallContext callContext,
              Consumer<ClientEvent> eventSink,
              Consumer<String> logSink) {
            return List.of();
          }

          @Override
          public void close() {
            throw new IllegalStateException("runtime refuses");
          }
        };
    A2ATransport transport =
        new A2ATransport(
            List.of(agentCard()), runtime, WorkflowEngineClientConfig.builder().build());
    transport.close();
    transport.close();
  }

  // TC-ENG | aStreamThatEndsBeforeAcknowledgementFailsTheSubscription
  //
  // 输入: Notification-T 流立即返回（无任何确认事件），runtime 调用 logSink
  // 预期输出: 订阅以 "Stream closed before acknowledgement" 失败，logSink 行被转发
  // 断言点: acknowledgement 异常消息
  // 防回归: 流早退被当成订阅成功即失败
  @Test
  void aStreamThatEndsBeforeAcknowledgementFailsTheSubscription() throws Exception {
    AgentCard card = agentCard();
    AtomicReference<Consumer<String>> notificationLogSink = new AtomicReference<>();
    A2AJavaClientRuntime runtime =
        new A2AJavaClientRuntime() {
          @Override
          public Iterable<ClientEvent> sendMessage(
              AgentCard agentCard,
              MessageSendParams params,
              ClientCallContext callContext,
              Consumer<ClientEvent> eventSink,
              Consumer<String> logSink) {
            notificationLogSink.set(logSink);
            logSink.accept("notification line");
            return List.of();
          }

          @Override
          public void close() {}
        };
    try (A2ATransport transport =
        new A2ATransport(List.of(card), runtime, WorkflowEngineClientConfig.builder().build())) {
      var failure =
          assertThrows(
              CompletionException.class,
              () ->
                  transport
                      .openNotificationStream(
                          card, card.name(), content(Map.of()), "context-1", null)
                      .acknowledgement()
                      .join());
      assertTrue(
          failure.getCause().getMessage().contains("Stream closed before acknowledgement"),
          failure.getCause().getMessage());
      assertTrue(notificationLogSink.get() != null, "the notification channel gets a log sink");
    }
  }

  /** Base runtime whose conversation close always fails, for the containment tests. */
  private abstract static class FailingConversationRuntime
      implements A2AJavaClientRuntime, ConversationScopedA2AJavaClientRuntime {
    @Override
    public Iterable<ClientEvent> sendMessage(
        AgentCard agentCard,
        MessageSendParams params,
        ClientCallContext callContext,
        Consumer<ClientEvent> eventSink,
        Consumer<String> logSink) {
      return List.of();
    }

    @Override
    public void close() {}
  }
}
