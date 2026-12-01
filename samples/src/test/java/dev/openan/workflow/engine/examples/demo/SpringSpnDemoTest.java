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
package dev.openan.workflow.engine.examples.demo;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.openan.workflow.engine.model.SendMessageResult;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SpringSpnDemoTest {

  @Test
  void demoOnlyReportsSuccessForACompletedWorkbenchTask() {
    assertDoesNotThrow(
        () ->
            SpringSpnDemo.requireCompleted(
                SendMessageResult.builder().taskState("TASK_STATE_COMPLETED").text("ok").build()));
    assertThrows(
        IllegalStateException.class,
        () ->
            SpringSpnDemo.requireCompleted(
                SendMessageResult.builder().taskState("TASK_STATE_FAILED").text("failed").build()));
    assertThrows(
        IllegalStateException.class,
        () -> SpringSpnDemo.requireCompleted(null),
        "a null result must fail loudly, not pass silently");
  }

  @Test
  void demoPropertiesCarryTheNegotiationSwitchAndScenarioFlag() {
    Map<String, Object> enabled =
        Map.of("a2a.demo-negotiation-enabled", Boolean.TRUE, "a2a.spn-demo", Boolean.TRUE);
    Map<String, Object> disabled =
        Map.of("a2a.demo-negotiation-enabled", Boolean.FALSE, "a2a.spn-demo", Boolean.TRUE);
    assertEquals(enabled, SpringSpnDemo.demoProperties(true));
    assertEquals(disabled, SpringSpnDemo.demoProperties(false));
  }

  // executionId() and workbenchEndpoint() are private helpers only reachable through run(),
  // which starts the full Spring Boot + OMC demo stack; they are registered as not unit-testable.
}
