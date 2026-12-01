/*
 * Copyright (c) 2026 Huawei Technologies Co., Ltd.
 * All Rights Reserved.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.openan.workflow.engine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.openan.workflow.engine.StubWorkflowEngineClient;
import dev.openan.workflow.engine.control.ControlPoint;
import dev.openan.workflow.engine.model.StepType;
import dev.openan.workflow.engine.model.Task;
import dev.openan.workflow.engine.model.TaskResult;
import dev.openan.workflow.engine.model.Workflow;
import dev.openan.workflow.engine.model.WorkflowStep;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.openan.observability.Observability;
import net.openan.observability.ObservationSpan;
import org.junit.jupiter.api.Test;

/**
 * Host-supplied workflow telemetry is a side channel: it may fail to start, to finish a step, or to
 * finish the workflow, and none of that may change the execution outcome.
 */
class WorkflowExecutorObservabilityTest {

  private ControlPoint selfLoopAnswering(TaskResult result) {
    return ControlPoint.builder()
        .onSelfTask(request -> CompletableFuture.completedFuture(result))
        .build();
  }

  private WorkflowStep selfLoopStep() {
    return WorkflowStep.builder()
        .name("diagnose")
        .stepType(StepType.SELF_LOOP)
        .subtasks(List.of(Task.builder().agent("local").description("diagnose").build()))
        .build();
  }

  private ObservationSpan span() {
    return mock(ObservationSpan.class);
  }

  private void observeSpans(Observability observe) {
    when(observe.trace(anyString(), any(), any())).thenReturn(span());
    when(observe.trace(anyString(), any(), any(), any())).thenReturn(span());
  }

  // TC-ENG | stepDispatchRunsInsideTheStepSpanWhenTelemetryIsWired
  //
  // 输入: 带 Observability 的 executor 跑一个 SELF_LOOP 步骤
  // 预期输出: 工作流成功；派发在 step span 上下文中执行（withStepContext 走非空遥测分支）
  // 断言点: ExecutionResult.success
  // 防回归: 遥测接入后派发脱上下文即失败
  @Test
  void stepDispatchRunsInsideTheStepSpanWhenTelemetryIsWired() {
    Observability observe = mock(Observability.class);
    observeSpans(observe);
    var executor =
        new WorkflowExecutor(
            Workflow.builder().name("flow").steps(List.of(selfLoopStep())).build(),
            selfLoopAnswering(TaskResult.success(List.of("ok"))),
            new StubWorkflowEngineClient(),
            null,
            "",
            "en",
            observe);

    var result = executor.run().join();

    assertTrue(result.isSuccess(), "a healthy telemetry backend never blocks execution");
    assertEquals(List.of("ok"), result.getStepOutputs().get("diagnose").get("diagnose"));
  }

  // TC-ENG | aTelemetryThatFailsToStartIsSkippedAndTheWorkflowStillRuns
  //
  // 输入: Observability.trace 在构造工作流 span 时抛 RuntimeException
  // 预期输出: 工作流照常成功（无遥测），不抛出
  // 断言点: ExecutionResult.success
  // 防回归: 遥测启动失败拖垮执行即失败
  @Test
  void aTelemetryThatFailsToStartIsSkippedAndTheWorkflowStillRuns() {
    Observability observe = mock(Observability.class);
    when(observe.trace(anyString(), any(), any()))
        .thenThrow(new RuntimeException("telemetry backend down"));

    var result =
        new WorkflowExecutor(
                Workflow.builder().name("flow").steps(List.of(selfLoopStep())).build(),
                selfLoopAnswering(TaskResult.success(List.of("ok"))),
                new StubWorkflowEngineClient(),
                null,
                "",
                "en",
                observe)
            .run()
            .join();

    assertTrue(result.isSuccess(), "a failing telemetry backend must not fail the workflow");
  }

  // TC-ENG | aStepSpanThatFailsToStartIsSkippedForThatStep
  //
  // 输入: 工作流 span 正常、步骤 span 启动时抛 RuntimeException
  // 预期输出: 该步骤照常执行，工作流成功
  // 断言点: ExecutionResult.success
  // 防回归: 步骤遥测失败影响步骤结果即失败
  @Test
  void aStepSpanThatFailsToStartIsSkippedForThatStep() {
    Observability observe = mock(Observability.class);
    when(observe.trace(anyString(), any(), any()))
        .thenAnswer(
            invocation -> {
              String name = invocation.getArgument(0, String.class);
              if (!name.startsWith("a2at.workflow")) {
                throw new RuntimeException("step span refused");
              }
              return span();
            });
    when(observe.trace(anyString(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              String name = invocation.getArgument(0, String.class);
              if (!name.startsWith("a2at.workflow")) {
                throw new RuntimeException("step span refused");
              }
              return span();
            });

    var result =
        new WorkflowExecutor(
                Workflow.builder().name("flow").steps(List.of(selfLoopStep())).build(),
                selfLoopAnswering(TaskResult.success(List.of("ok"))),
                new StubWorkflowEngineClient(),
                null,
                "",
                "en",
                observe)
            .run()
            .join();

    assertTrue(result.isSuccess(), "a step telemetry failure must not fail the step");
  }

  // TC-ENG | telemetryFailuresAtFinishNeverChangeTheOutcome
  //
  // 输入: Observability.metric 在步骤与工作流收尾时抛 RuntimeException
  // 预期输出: 步骤与工作流收尾照常，结果成功
  // 断言点: ExecutionResult.success
  // 防回归: 收尾遥测失败改变执行结果即失败
  @Test
  void telemetryFailuresAtFinishNeverChangeTheOutcome() {
    Observability observe = mock(Observability.class);
    observeSpans(observe);
    org.mockito.Mockito.doThrow(new RuntimeException("metric backend down"))
        .when(observe)
        .metric(anyString(), any(), any());

    var result =
        new WorkflowExecutor(
                Workflow.builder().name("flow").steps(List.of(selfLoopStep())).build(),
                selfLoopAnswering(TaskResult.success(List.of("ok"))),
                new StubWorkflowEngineClient(),
                null,
                "",
                "en",
                observe)
            .run()
            .join();

    assertTrue(result.isSuccess());
    assertNotNull(result.getHistory());
  }
}
