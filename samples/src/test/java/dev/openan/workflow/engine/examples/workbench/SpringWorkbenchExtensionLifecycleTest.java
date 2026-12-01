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
package dev.openan.workflow.engine.examples.workbench;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.openan.workflow.engine.examples.config.WorkbenchClientProperties;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Spring lifecycle behavior reachable without any external state: awaitFirstRecovery must honor
 * thread interruption instead of blocking shutdown. The degrade-to-workflow branches (start()
 * against unreachable demo agents) depend on whether the developer's machine serves the demo OMC
 * ports, so they are covered by the demo/E2E runs instead of asserting on machine state.
 */
@Timeout(60)
class SpringWorkbenchExtensionLifecycleTest {
  private String previousEnv;

  @BeforeEach
  void installOfflineProviderAndBlankEnv() {
    dev.openan.workflow.engine.examples.testsupport.OfflineA2ATLlmClient.install();
    previousEnv = System.getProperty("a2at.env.path");
    System.setProperty("a2at.env.path", dev.openan.workflow.engine.examples.testsupport.OfflineA2ATLlmClient.envPath());
  }

  @AfterEach
  void restoreEnv() {
    if (previousEnv == null) System.clearProperty("a2at.env.path");
    else System.setProperty("a2at.env.path", previousEnv);
  }

  @Test
  void awaitFirstRecoveryHonorsThreadInterruptionInsteadOfBlocking() throws Exception {
    WorkbenchClientProperties properties = new WorkbenchClientProperties();
    properties.setA2atEnvPath("   ");
    AgentCard card = new WorkbenchAgentCatalog().load().get(0);
    SpringWorkbenchExtensionLifecycle lifecycle =
        new SpringWorkbenchExtensionLifecycle(properties, card);
    // Install a not-started lifecycle instance directly; only the interruption contract is under
    // test here, and a started lifecycle requires the full demo platform.
    Field field = SpringWorkbenchExtensionLifecycle.class.getDeclaredField("lifecycle");
    field.setAccessible(true);
    field.set(
        lifecycle,
        new WorkbenchExtensionLifecycle(
            null, true, dev.openan.workflow.engine.examples.testsupport.OfflineA2ATLlmClient.envPath(), () -> null, null));

    Thread.currentThread().interrupt();
    try {
      assertFalse(lifecycle.awaitFirstRecovery(Duration.ofMillis(100)));
      assertTrue(Thread.interrupted(), "the interrupted flag must be restored");
    } finally {
      Thread.interrupted();
    }
  }

  /** Writes a card file pointing at an unreachable local port and selects it for this test. */
  private static Path unreachableCard(Path temp) throws Exception {
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    try (var input =
        SpringWorkbenchExtensionLifecycleTest.class.getResourceAsStream(
            "/agentcard/spn_domain_agent_city2.json")) {
      var card = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(input);
      ((com.fasterxml.jackson.databind.node.ObjectNode) card.path("supportedInterfaces").get(0))
          .put("url", "http://127.0.0.1:1/a2a/json");
      card.remove(java.util.List.of("securitySchemes", "securityRequirements"));
      card.put("name", "downstream-agent");
      Path file = temp.resolve("downstream-agent.json");
      mapper.writeValue(file.toFile(), card);
      return file;
    }
  }

  private static String previousLocations;

  @BeforeEach
  void rememberCardLocations() {
    previousLocations = System.getProperty("A2A_AGENT_CARD_LOCATIONS");
  }

  @AfterEach
  void restoreCardLocations() {
    if (previousLocations == null) System.clearProperty("A2A_AGENT_CARD_LOCATIONS");
    else System.setProperty("A2A_AGENT_CARD_LOCATIONS", previousLocations);
  }

  // TC-ENG | startIsIdempotentWhileAnActiveLifecycleIsInstalled
  //
  // 输入: ApplicationReadyEvent 触发 start() 时已有一个 active lifecycle
  // 预期输出: 直接返回，不再重建订阅
  // 断言点: 第二次 start() 不抛出、不改变已装实例
  // 防回归: start() 重复初始化导致订阅泄漏即失败
  @Test
  void startIsIdempotentWhileAnActiveLifecycleIsInstalled(@TempDir Path temp) throws Exception {
    Path card = unreachableCard(temp);
    System.setProperty("A2A_AGENT_CARD_LOCATIONS", card.toUri().toString());
    WorkbenchClientProperties properties = new WorkbenchClientProperties();
    properties.setA2atEnvPath("   ");
    AgentCard agentCard = new WorkbenchAgentCatalog().load().get(0);
    SpringWorkbenchExtensionLifecycle lifecycle =
        new SpringWorkbenchExtensionLifecycle(properties, agentCard);
    // A real lifecycle whose transport is already installed counts as active; a full started
    // lifecycle requires the demo platform, so the transport is installed directly.
    WorkbenchExtensionLifecycle active =
        new WorkbenchExtensionLifecycle(
            null,
            true,
            dev.openan.workflow.engine.examples.testsupport.OfflineA2ATLlmClient.envPath(),
            () -> null,
            null);
    Field transportField =
        WorkbenchExtensionLifecycle.class.getDeclaredField("notificationTransport");
    transportField.setAccessible(true);
    transportField.set(
        active,
        new dev.openan.workflow.engine.client.A2ATransport(
            java.util.List.of(agentCard),
            null,
            dev.openan.workflow.engine.client.WorkflowEngineClientConfig.builder().build()));
    Field field = SpringWorkbenchExtensionLifecycle.class.getDeclaredField("lifecycle");
    field.setAccessible(true);
    field.set(lifecycle, active);

    lifecycle.start();
    lifecycle.start();

    assertTrue(active == field.get(lifecycle), "the active instance is kept");
    assertTrue(active.isActive(), "the installed transport counts as active");
  }

  // TC-ENG | aFailedCleanupStopsStartupAndLeavesNoHalfStartedLifecycle
  //
  // 输入: task cleanup 开启 + failFast，目标 agent 不可达
  // 预期输出: start() 抛 TaskCleanupException，候选 lifecycle 已关闭，bean 里没有残留实例
  // 断言点: 异常类型 + lifecycle 字段为 null
  // 防回归: 清理失败后仍保留半启动订阅即失败
  @Test
  void aFailedCleanupStopsStartupAndLeavesNoHalfStartedLifecycle(@TempDir Path temp)
      throws Exception {
    // The downstream card is unreachable; the local agent card stays a real classpath card so the
    // cleanup pass targets the unreachable downstream agent.
    Path downstream = unreachableCard(temp);
    String localCard = "classpath:agentcard/spn_domain_agent_city2.json";
    // The local card loads first so its name is the local agent; the unreachable downstream card
    // is what the stale-task cleanup targets.
    System.setProperty(
        "A2A_AGENT_CARD_LOCATIONS", localCard + "," + downstream.toUri().toString());
    WorkbenchClientProperties properties = new WorkbenchClientProperties();
    properties.setA2atEnvPath("   ");
    properties.setTaskCleanupEnabled(true);
    properties.setTaskCleanupFailFast(true);
    properties.setTaskCleanupPageSize(10);
    properties.setTaskCleanupMaxTasks(10);
    AgentCard agentCard = new WorkbenchAgentCatalog().load().get(0);
    SpringWorkbenchExtensionLifecycle lifecycle =
        new SpringWorkbenchExtensionLifecycle(properties, agentCard);

    assertThrows(
        WorkbenchExtensionLifecycle.TaskCleanupException.class,
        lifecycle::start,
        "fail-fast cleanup must stop startup against an unreachable agent");

    Field field = SpringWorkbenchExtensionLifecycle.class.getDeclaredField("lifecycle");
    field.setAccessible(true);
    assertNull(field.get(lifecycle), "a failed start leaves no lifecycle behind");
    assertFalse(lifecycle.awaitFirstRecovery(Duration.ZERO), "no recovery observation either");
  }

  // TC-ENG | aPrePositionFailureDegradesToWorkflowInsteadOfFailingTheBean
  //
  // 输入: cleanup 关闭，A2A-T env 路径不可用（预置扩展构造必然失败）
  // 预期输出: start() 不抛出，lifecycle 保持 null，工作流照常
  // 断言点: start() 正常返回 + lifecycle 为 null
  // 防回归: 预置失败打断 Spring 启动即失败
  @Test
  void aPrePositionFailureDegradesToWorkflowInsteadOfFailingTheBean(@TempDir Path temp)
      throws Exception {
    Path downstream = unreachableCard(temp);
    String localCard = "classpath:agentcard/spn_domain_agent_city2.json";
    System.setProperty(
        "A2A_AGENT_CARD_LOCATIONS", localCard + "," + downstream.toUri().toString());
    // A present-but-empty env file makes the pre-positioner fail while resolveEnvPath still
    // resolves, so start() takes the degrade-to-workflow branch.
    Path emptyEnv = temp.resolve("empty.env");
    Files.writeString(emptyEnv, "# no A2A-T configuration at all" + System.lineSeparator());
    String previousPath = System.getProperty("a2at.env.path");
    System.setProperty("a2at.env.path", emptyEnv.toString());
    try {
      WorkbenchClientProperties properties = new WorkbenchClientProperties();
      properties.setA2atEnvPath("   ");
      properties.setTaskCleanupEnabled(false);
      AgentCard agentCard = new WorkbenchAgentCatalog().load().get(0);
      SpringWorkbenchExtensionLifecycle lifecycle =
          new SpringWorkbenchExtensionLifecycle(properties, agentCard);

      lifecycle.start();

      Field field = SpringWorkbenchExtensionLifecycle.class.getDeclaredField("lifecycle");
      field.setAccessible(true);
      assertNull(
          field.get(lifecycle), "a degraded start keeps the bean alive without a lifecycle");
    } finally {
      if (previousPath == null) System.clearProperty("a2at.env.path");
      else System.setProperty("a2at.env.path", previousPath);
    }
  }
}
