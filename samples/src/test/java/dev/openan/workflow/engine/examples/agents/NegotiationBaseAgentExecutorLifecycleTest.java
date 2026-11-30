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
package dev.openan.workflow.engine.examples.agents;

import static dev.openan.workflow.engine.examples.testsupport.ExecutorTestHarness.contextWithMetadata;
import static dev.openan.workflow.engine.examples.testsupport.ExecutorTestHarness.emitter;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.openan.workflow.engine.client.A2ATExtension;
import dev.openan.workflow.engine.examples.demo.SpnCasePrompts;
import dev.openan.workflow.engine.examples.testsupport.ExecutorTestHarness.RecordingEventQueue;
import dev.openan.workflow.engine.examples.testsupport.OfflineA2ATLlmClient;
import dev.openan.workflow.engine.examples.util.A2ATInitialization;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.openan.a2at.sdk.client.A2ATClient;
import net.openan.a2at.sdk.core.model.MetadataContent;
import net.openan.a2at.sdk.core.model.NegotiationContext;
import net.openan.a2at.sdk.core.model.NegotiationPerformative;
import net.openan.a2at.sdk.core.model.StandardTemplates;
import net.openan.a2at.sdk.negotiation.content.InformationProposeContent;
import net.openan.a2at.sdk.negotiation.content.NegotiationItem;
import net.openan.a2at.sdk.negotiation.content.NegotiationProposeData;
import net.openan.a2at.sdk.server.A2ATServer;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Unit behavior of the negotiation-capable agent base: new-task handling against the offline SDK
 * validator (including the wrong-template contract), Notification-T subscription handling with
 * heartbeat and pushed recovery events, and the server-validator environment fail-fast rules.
 */
@Timeout(60)
class NegotiationBaseAgentExecutorLifecycleTest {
  private String previousEnv;
  private String previousHeartbeat;

  @BeforeEach
  void installOfflineProvider() {
    OfflineA2ATLlmClient.install();
    previousEnv = System.getProperty("a2at.env.path");
    System.setProperty("a2at.env.path", OfflineA2ATLlmClient.envPath());
    previousHeartbeat = System.getProperty("a2at.notification.heartbeat.seconds");
    System.setProperty("a2at.notification.heartbeat.seconds", "1");
  }

  @AfterEach
  void restoreProperties() {
    restore("a2at.env.path", previousEnv);
    restore("a2at.notification.heartbeat.seconds", previousHeartbeat);
  }

  private static void restore(String key, String value) {
    if (value == null) System.clearProperty(key);
    else System.setProperty(key, value);
  }

  private static final class TestExecutor extends NegotiationBaseAgentExecutor {
    String envPath = OfflineA2ATLlmClient.envPath();

    @Override
    protected String resolveEnvPath() {
      return envPath;
    }

    @Override
    protected String executeBusiness(
        org.a2aproject.sdk.server.agentexecution.RequestContext ctx,
        org.a2aproject.sdk.server.tasks.AgentEmitter emitter,
        SpnTaskInput input) {
      return "1. 诊断结果：成功\n2. 诊断结果详情：离线单元测试\n3. 修复建议：无需修复";
    }
  }

  private static String generatedTaskPrompt() {
    var sdk =
        A2ATInitialization.create(
            () -> new A2ATClient(java.nio.file.Path.of(OfflineA2ATLlmClient.envPath())));
    return sdk.generateTaskPromptFromDataWithSchema(
            SpnCasePrompts.privateLineComplaintData(),
            SpnCasePrompts.privateLineComplaintSchema(),
            StandardTemplates.PRIVATE_LINE_COMPLAINT.uri())
        .promptText();
  }

  private static String canonicalNotificationPrompt() {
    var data = SpnCasePrompts.subscribeServiceRecoveryData();
    return "## 订阅条件\n"
        + data.get("订阅条件")
        + "\n\n## 上报通知数据格式\n"
        + data.get("上报通知数据格式");
  }

  private static Map<String, Object> generatedProposeMetadata() {
    var sdk =
        A2ATInitialization.create(
            () -> new A2ATClient(java.nio.file.Path.of(OfflineA2ATLlmClient.envPath())));
    var generated =
        sdk.generateNegotiationProposePromptFromData(
            new NegotiationProposeData(
                new NegotiationContext(UUID.randomUUID().toString(), 1, 3, NegotiationPerformative.PROPOSE),
                new InformationProposeContent(
                    List.of(new NegotiationItem("接入端口名称", "x")), "AND")),
            StandardTemplates.INFORMATION_NEGOTIATION_PROPOSE.uri());
    return generated.buildMetadataContent();
  }

  @Test
  void validNewTaskRunsBusinessLogicAndUsesTheDefaultHooks() throws Exception {
    TestExecutor executor = new TestExecutor();
    RecordingEventQueue queue = new RecordingEventQueue();
    var context = contextWithMetadata(
        Map.of(
            A2ATExtension.TASK_T.uri(),
            generatedTaskPrompt(),
            MetadataContent.TEMPLATE_URI_METADATA_KEY,
            StandardTemplates.PRIVATE_LINE_COMPLAINT.uri()));

    executor.execute(context, emitter(context, queue));

    assertTrue(
        queue.events().stream()
            .anyMatch(
                event ->
                    event instanceof TaskStatusUpdateEvent status
                        && status.status().state() == TaskState.TASK_STATE_COMPLETED),
        "a valid task must complete: " + queue.events());
    TaskArtifactUpdateEvent artifact =
        queue.events().stream()
            .filter(event -> event instanceof TaskArtifactUpdateEvent)
            .map(event -> (TaskArtifactUpdateEvent) event)
            .findFirst()
            .orElseThrow();
    assertEquals("TestExecutor result", artifact.artifact().name(), "default artifact hook");
    assertTrue(artifact.artifact().metadata().isEmpty(), "default response metadata hook");
  }

  @Test
  void taskWithTheWrongTemplateIsRejectedInsteadOfBeingInterpreted() throws Exception {
    TestExecutor executor = new TestExecutor();
    RecordingEventQueue queue = new RecordingEventQueue();
    var context = contextWithMetadata(
        Map.of(
            A2ATExtension.TASK_T.uri(),
            generatedTaskPrompt(),
            MetadataContent.TEMPLATE_URI_METADATA_KEY,
            StandardTemplates.SERVICE_RECOVERY.uri()));

    executor.execute(context, emitter(context, queue));

    assertTrue(
        queue.events().stream()
            .anyMatch(
                event ->
                    event instanceof TaskStatusUpdateEvent status
                        && status.status().state() == TaskState.TASK_STATE_FAILED
                        && status.status().message().parts().stream()
                            .anyMatch(part -> part.toString().contains("Unexpected templateUri"))),
        "a wrong template must fail the task: " + queue.events());
  }

  @Test
  void negotiationContextParsingReturnsNullWithoutAContextMap() {
    assertNull(NegotiationBaseAgentExecutor.parseNegotiationContext(null));
    assertNull(NegotiationBaseAgentExecutor.parseNegotiationContext(Map.of("other", 1)));
    assertNotNull(
        NegotiationBaseAgentExecutor.parseNegotiationContext(generatedProposeMetadata()),
        "a propose prompt metadata carries the parsed context");
  }

  @Test
  void recoveryNotificationsRequireBothNameAndContent() {
    TestExecutor executor = new TestExecutor();
    assertThrows(
        IllegalArgumentException.class, () -> executor.pushRecoveryNotification(null, "c"));
    assertThrows(
        IllegalArgumentException.class, () -> executor.pushRecoveryNotification("  ", "c"));
    assertThrows(
        IllegalArgumentException.class, () -> executor.pushRecoveryNotification("plan", null));
    assertThrows(
        IllegalArgumentException.class, () -> executor.pushRecoveryNotification("plan", " "));
    assertThrows(
        IllegalArgumentException.class, () -> executor.pushRecoveryNotification("plan", ""));
  }

  @Test
  void serverValidatorFailsFastWithoutEnvAndCachesTheBuiltServer() {
    TestExecutor withoutEnv = new TestExecutor();
    withoutEnv.envPath = null;
    IllegalStateException missing = assertThrows(IllegalStateException.class, withoutEnv::a2atServer);
    assertTrue(missing.getMessage().contains("A2A-T SDK configuration is required"));

    TestExecutor withBadEnv = new TestExecutor();
    withBadEnv.envPath = "Z:/definitely/missing/env.file";
    IllegalStateException failed =
        assertThrows(IllegalStateException.class, withBadEnv::a2atServer);
    assertTrue(failed.getMessage().contains("initialization failed"));

    TestExecutor valid = new TestExecutor();
    A2ATServer first = valid.a2atServer();
    assertNotNull(first);
    assertSame(first, valid.a2atServer(), "the built server is cached per executor");
  }

  @Test
  void invalidNotificationPromptIsRejectedWithoutOpeningTheStream() throws Exception {
    TestExecutor executor = new TestExecutor();
    RecordingEventQueue queue = new RecordingEventQueue();
    var context = contextWithMetadata(
        Map.of(
            A2ATExtension.NOTIFICATION_T.uri(),
            "   ",
            MetadataContent.TEMPLATE_URI_METADATA_KEY,
            StandardTemplates.SERVICE_RECOVERY.uri()));

    executor.execute(context, emitter(context, queue));

    assertTrue(
        queue.events().stream()
            .anyMatch(
                event ->
                    event instanceof TaskStatusUpdateEvent status
                        && status.status().state() == TaskState.TASK_STATE_FAILED),
        "a blank notification payload must be rejected: " + queue.events());
    assertNull(executor.getNotificationSubscription());
  }

  @Test
  void validSubscriptionHeartbeatsAndForwardsPushedRecoveryEvents() throws Exception {
    TestExecutor executor = new TestExecutor();
    RecordingEventQueue queue = new RecordingEventQueue();
    var context = contextWithMetadata(
        Map.of(
            A2ATExtension.NOTIFICATION_T.uri(),
            canonicalNotificationPrompt(),
            MetadataContent.TEMPLATE_URI_METADATA_KEY,
            StandardTemplates.SERVICE_RECOVERY.uri()));
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread execution =
        new Thread(
            () -> {
              try {
                executor.execute(context, emitter(context, queue));
              } catch (Throwable error) {
                failure.set(error);
              }
            },
            "notification-stream-under-test");
    execution.setDaemon(true);
    execution.start();

    try {
      awaitEvent(
          queue,
          event ->
              event instanceof TaskStatusUpdateEvent status
                  && status.status().state() == TaskState.TASK_STATE_WORKING
                  && status.status().message().parts().stream()
                      .anyMatch(part -> part.toString().contains("订阅成功")),
          10);

      executor.pushRecoveryPlan(
          "### 业务抢通事件\n1. 业务抢通方案执行状态：未启动\n2. 投诉诊断任务流水号：task-1");
      awaitEvent(
          queue,
          event ->
              event instanceof TaskArtifactUpdateEvent artifact
                  && "recovery-plan".equals(artifact.artifact().name()),
          10);
      awaitEvent(
          queue,
          event ->
              event instanceof TaskStatusUpdateEvent status
                  && status.status().message().parts().stream()
                      .anyMatch(part -> part.toString().contains("heartbeat")),
          5);
      assertNotNull(executor.getNotificationSubscription());
    } finally {
      execution.interrupt();
      execution.join(TimeUnit.SECONDS.toMillis(10));
    }
    assertNull(failure.get(), "the interrupted stream must end cleanly: " + failure.get());
    assertTrue(!execution.isAlive(), "the stream thread must end after interruption");
  }

  private static void awaitEvent(
      RecordingEventQueue queue,
      java.util.function.Predicate<Event> predicate,
      long seconds)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(seconds);
    while (System.currentTimeMillis() < deadline) {
      if (queue.events().stream().anyMatch(predicate)) return;
      Thread.sleep(50);
    }
    assertTrue(
        false, "expected event did not arrive within " + seconds + "s: " + queue.events());
  }
}
