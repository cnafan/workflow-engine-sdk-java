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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.openan.workflow.engine.examples.config.WorkbenchClientProperties;
import java.lang.reflect.Field;
import java.time.Duration;
import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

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
}
