/*
 * Copyright (c) 2026 Huawei Technologies Co., Ltd.
 * All Rights Reserved.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.openan.workflow.engine.examples.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.openan.workflow.engine.examples.testsupport.OfflineA2ATLlmClient;
import java.lang.reflect.Field;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Failure paths of the workbench extension lifecycle itself: an already-active start must be a
 * no-op, a fail-fast stale-task cleanup against an unreachable agent must stop startup with a
 * {@link WorkbenchExtensionLifecycle.TaskCleanupException}, and the convenience constructor keeps
 * the documented default acknowledgement timeout.
 */
@Timeout(120)
class WorkbenchLifecycleFailurePathsTest {
  private String previousEnv;
  private String previousLocations;

  @BeforeEach
  void installOfflineProviderAndRememberState() {
    OfflineA2ATLlmClient.install();
    previousEnv = System.getProperty("a2at.env.path");
    System.setProperty("a2at.env.path", OfflineA2ATLlmClient.envPath());
    previousLocations = System.getProperty("A2A_AGENT_CARD_LOCATIONS");
  }

  @AfterEach
  void restoreState() {
    if (previousEnv == null) System.clearProperty("a2at.env.path");
    else System.setProperty("a2at.env.path", previousEnv);
    if (previousLocations == null) System.clearProperty("A2A_AGENT_CARD_LOCATIONS");
    else System.setProperty("A2A_AGENT_CARD_LOCATIONS", previousLocations);
  }

  /** Writes a card file pointing at an unreachable local port and selects it for this test. */
  private static Path unreachableCard(Path temp) throws Exception {
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    try (var input =
        WorkbenchLifecycleFailurePathsTest.class.getResourceAsStream(
            "/agentcard/spn_domain_agent_city2.json")) {
      var card = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(input);
      ((com.fasterxml.jackson.databind.node.ObjectNode) card.path("supportedInterfaces").get(0))
          .put("url", "http://127.0.0.1:1/a2a/json");
      card.remove(java.util.List.of("securitySchemes", "securityRequirements"));
      Path file = temp.resolve("unreachable-city2.json");
      mapper.writeValue(file.toFile(), card);
      return file;
    }
  }

  // TC-ENG | startSkipsWhenTheNotificationTransportIsAlreadyActive
  //
  // 输入: notificationTransport 已存在时再次 start()
  // 预期输出: START_SKIPPED 直接返回，不重建订阅
  // 断言点: 不抛出；已装 transport 未被替换或关闭
  // 防回归: start() 重入重建订阅即失败
  @Test
  void startSkipsWhenTheNotificationTransportIsAlreadyActive(@TempDir Path temp) throws Exception {
    System.setProperty("A2A_AGENT_CARD_LOCATIONS", unreachableCard(temp).toUri().toString());
    WorkbenchExtensionLifecycle lifecycle =
        new WorkbenchExtensionLifecycle(null, true, OfflineA2ATLlmClient.envPath(), () -> null, null);
    Field field = WorkbenchExtensionLifecycle.class.getDeclaredField("notificationTransport");
    field.setAccessible(true);
    var agentCards = new dev.openan.workflow.engine.examples.workbench.WorkbenchAgentCatalog().load();
    dev.openan.workflow.engine.client.A2ATransport active =
        new dev.openan.workflow.engine.client.A2ATransport(
            agentCards,
            null,
            dev.openan.workflow.engine.client.WorkflowEngineClientConfig.builder().build());
    field.set(lifecycle, active);

    lifecycle.start();

    assertTrue(lifecycle.isActive(), "an installed transport counts as active");
    assertTrue(active == field.get(lifecycle), "start() must not replace the active transport");
    lifecycle.close();
  }

  // TC-ENG | failFastCleanupTurnsAnUnreachableAgentIntoTaskCleanupException
  //
  // 输入: task cleanup 开启 + failFast，agent 不可达（127.0.0.1:1）
  // 预期输出: start() 抛 TaskCleanupException
  // 断言点: 异常类型
  // 防回归: 清理失败被静默吞掉即失败
  @Test
  void failFastCleanupTurnsAnUnreachableAgentIntoTaskCleanupException(@TempDir Path temp)
      throws Exception {
    System.setProperty("A2A_AGENT_CARD_LOCATIONS", unreachableCard(temp).toUri().toString());
    WorkbenchExtensionLifecycle lifecycle =
        new WorkbenchExtensionLifecycle(
            null,
            true,
            OfflineA2ATLlmClient.envPath(),
            () -> null,
            null,
            null,
            true,
            true,
            10,
            10,
            "city2-agent");

    assertThrows(
        WorkbenchExtensionLifecycle.TaskCleanupException.class,
        lifecycle::start,
        "fail-fast cleanup must surface an unreachable agent");
  }

  // TC-ENG | theConvenienceConstructorKeepsTheDefaultAckTimeout
  //
  // 输入: 11 参构造器（不含 ackTimeout）
  // 预期输出: notificationAckTimeoutSeconds 为引擎默认值
  // 断言点: 反射读取的字段值
  // 防回归: 默认值被改动而调用方未同步即失败
  @Test
  void theConvenienceConstructorKeepsTheDefaultAckTimeout() throws Exception {
    WorkbenchExtensionLifecycle lifecycle =
        new WorkbenchExtensionLifecycle(
            null,
            true,
            OfflineA2ATLlmClient.envPath(),
            () -> null,
            null,
            null,
            false,
            true,
            100,
            1000,
            "city2-agent");

    Field field = WorkbenchExtensionLifecycle.class.getDeclaredField("notificationAckTimeoutSeconds");
    field.setAccessible(true);
    assertEquals(
        dev.openan.workflow.engine.client.WorkflowEngineClientConfig
            .DEFAULT_NOTIFICATION_ACK_TIMEOUT_SECONDS,
        ((Number) field.get(lifecycle)).longValue(),
        "the convenience constructor documents the default acknowledgement timeout");
  }
}
