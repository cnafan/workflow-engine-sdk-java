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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.openan.workflow.engine.client.A2ATExtension;
import dev.openan.workflow.engine.examples.demo.SpnCasePrompts;
import dev.openan.workflow.engine.examples.testsupport.OfflineA2ATLlmClient;
import dev.openan.workflow.engine.model.MessageContent;
import dev.openan.workflow.engine.model.RouteDecision;
import dev.openan.workflow.engine.model.RouteRequest;
import dev.openan.workflow.engine.model.TaskRequest;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The demo control point must generate Task-T content from the request's structured input with the
 * offline A2A-T SDK, and conditional edges without a host routing policy must fail fast instead of
 * being silently routed.
 */
class WorkbenchControlPointTest {
  private String previousEnv;

  @BeforeEach
  void installOfflineProviderAndEnv() {
    OfflineA2ATLlmClient.install();
    previousEnv = System.getProperty("a2at.env.path");
    System.setProperty("a2at.env.path", OfflineA2ATLlmClient.envPath());
  }

  @AfterEach
  void restoreEnv() {
    if (previousEnv == null) System.clearProperty("a2at.env.path");
    else System.setProperty("a2at.env.path", previousEnv);
  }

  private static TaskRequest city1Request() {
    return TaskRequest.builder()
        .taskId("task-1")
        .agentName("SPN Domain Agent City1")
        .executionId("exec-1")
        .stepName("diagnosis_city1")
        .instruction("诊断SPN专线故障")
        .input(dev.openan.workflow.engine.model.BusinessInput.data(SpnCasePrompts.privateLineComplaintData()))
        .build();
  }

  @Test
  void noArgConstructorResolvesTheEnvPathAndGeneratesTaskTContent() {
    WorkbenchControlPoint controlPoint = new WorkbenchControlPoint();

    MessageContent content = controlPoint.onTask(city1Request()).join();

    assertNotNull(content);
    assertTrue(content.metadata().containsKey(A2ATExtension.TASK_T.uri()));
    assertTrue(
        content.metadata().get(A2ATExtension.TASK_T.uri()).toString().contains("P781-"),
        "the generated prompt must carry the actual City1 fault port");
    assertTrue(content.metadata().containsKey("templateUri"));
  }

  @Test
  void conditionalEdgesWithoutAHostRoutingPolicyFailFast() {
    WorkbenchControlPoint controlPoint = new WorkbenchControlPoint();
    RouteRequest request =
        new RouteRequest(
            "exec-1",
            "diagnosis_city1",
            "merge_analysis",
            "city1_failed",
            new dev.openan.workflow.engine.model.WorkflowInput("exec-1", List.of()),
            List.of());

    CompletionException error =
        assertThrows(CompletionException.class, () -> controlPoint.onRoute(request).join());

    assertInstanceOf(IllegalStateException.class, error.getCause());
    assertTrue(
        error.getCause().getMessage().contains("diagnosis_city1 -> merge_analysis"),
        "the failure must name the un-routable edge: " + error.getCause().getMessage());
  }

  @Test
  void onSelfTaskMergesUpstreamResultsWithTheDocumentedOfflineFallback() {
    WorkbenchControlPoint controlPoint = new WorkbenchControlPoint();
    TaskRequest request =
        TaskRequest.builder()
            .taskId("merge-1")
            .agentName("Workbench")
            .executionId("exec-1")
            .stepName("merge_analysis")
            .instruction("汇总两地市OMC诊断结论")
            .build();

    var result = controlPoint.onSelfTask(request).join();

    assertTrue(result.isSuccess());
    assertEquals(1, result.getOutputs().size());
    assertTrue(
        result.getOutputs().get(0).toString().contains("汇总分析"),
        "with the demo LLM disabled the documented offline merge fallback is used");
  }
}
