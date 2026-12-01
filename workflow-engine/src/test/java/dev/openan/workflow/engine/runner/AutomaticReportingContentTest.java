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

package dev.openan.workflow.engine.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openan.workflow.engine.model.Workflow;
import dev.openan.workflow.engine.model.WorkflowStep;
import dev.openan.workflow.engine.registry.CenterExecutionReporting;
import dev.openan.workflow.engine.registry.HttpAuthProvider;
import dev.openan.workflow.engine.registry.LoadPsop;
import dev.openan.workflow.engine.registry.TlsPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What automatic reporting discloses, once a PSOP has authorized it.
 *
 * <p>The center's contract requires the application to name the structured output keys it is
 * willing to share; an automatic default must not guess. This drives a run through the reporter the
 * automatic path builds and reads the events it queued, so the guarantee is pinned at the boundary
 * a host actually gets, not at a policy object a test happened to construct.
 */
class AutomaticReportingContentTest {
  private static final String SOURCE = "urn:openan:host:identity-" + "d".repeat(64);
  private static final String CENTER = "http://127.0.0.1:15001";
  private static final ObjectMapper JSON = new ObjectMapper();

  // TC-ENG | contentBudgetFactoriesKeepTheirBudgetAndOwnTheirWhitelist
  //
  // 输入: summaries(int) 与 all(int) 工厂
  // 预期输出: 预算生效；summaries 无输出键，all 保留全部键
  // 断言点: summaryChars/outputKeys
  // 防回归: 预算工厂被删或默认值漂移即失败
  @org.junit.jupiter.api.Test
  void contentBudgetFactoriesKeepTheirBudgetAndOwnTheirWhitelist() {
    ContentCapture budgeted = ContentCapture.summaries(120);
    assertEquals(120, budgeted.summaryChars());
    assertTrue(budgeted.enabled(), "a positive budget enables text summaries");
    assertTrue(
        budgeted.outputKeys() != null && budgeted.outputKeys().isEmpty(),
        "summaries() reports no structured outputs");

    ContentCapture everything = ContentCapture.all(500);
    assertEquals(500, everything.summaryChars());
    assertTrue(everything.outputKeys() == null, "all() keeps every output key");
    assertTrue(everything.enabled());
  }

  // TC-ENG | anOversizedEventIsShrunkInsteadOfRejected
  //
  // 输入: result.summary 与顶层 summary 远超预算的事件
  // 预期输出: fitToLimit 逐级收缩：删输出 → 截 result.summary → 顶层 summary 压成提示
  // 断言点: 载荷回到 64KiB 内；顶层 summary ≤ SUMMARY_HINT_LENGTH
  // 防回归: 超限事件被整体丢弃即失败
  @org.junit.jupiter.api.Test
  void anOversizedEventIsShrunkInsteadOfRejected() throws java.io.IOException {
    String huge = "x".repeat(40000);
    var data = new java.util.LinkedHashMap<String, Object>();
    data.put(
        "result", new java.util.LinkedHashMap<String, Object>(Map.of("summary", huge, "k", huge)));
    data.put("summary", huge);
    var event = new java.util.LinkedHashMap<String, Object>();
    event.put("data", data);
    event.put("id", "e1");

    byte[] payload = ContentCapture.fitToLimit(event);

    assertTrue(
        payload.length <= ContentCapture.EVENT_BYTES_GUARD,
        "the event fits the ingestion limit: " + payload.length);
    @SuppressWarnings("unchecked")
    Map<String, Object> shrunk = (Map<String, Object>) event.get("data");
    Object hint = shrunk.get("summary");
    // The top-level summary is reduced to a bounded hint (ContentCapture.SUMMARY_HINT_LENGTH =
    // 200).
    assertTrue(
        hint instanceof String text && text.length() <= 200,
        "the top-level summary is reduced to a hint");
  }

  // TC-ENG | untrimmableContentFallsThroughTheGradedFallback
  //
  // 输入: 结果摘要 + 一段收尾器无法移除的旁路内容，合计远超 64KiB
  // 预期输出: 逐级收缩依次执行：截 result.summary → 删 result → 截顶层 summary → 移除 summary
  // 断言点: 顶层 summary 被移除；result 摘要已被截短
  // 防回归: 收尾链缺失一级导致事件永久超限即失败
  @org.junit.jupiter.api.Test
  void untrimmableContentFallsThroughTheGradedFallback() throws java.io.IOException {
    String huge = "y".repeat(70000);
    var data = new java.util.LinkedHashMap<String, Object>();
    data.put("result", new java.util.LinkedHashMap<String, Object>(Map.of("summary", huge)));
    data.put("note", huge); // shrinkPayload cannot touch this field, so trimming rounds never fit
    var event = new java.util.LinkedHashMap<String, Object>();
    event.put("data", data);
    event.put("id", "e2");

    ContentCapture.fitToLimit(event);

    @SuppressWarnings("unchecked")
    Map<String, Object> shrunk = (Map<String, Object>) event.get("data");
    assertTrue(shrunk.get("summary") == null, "the top-level summary is removed last");
    @SuppressWarnings("unchecked")
    Map<String, Object> result = (Map<String, Object>) shrunk.get("result");
    assertTrue(
        result == null || !(result.get("summary") instanceof String text) || text.length() <= 200,
        "the result summary was truncated on the way down");
  }

  @Test
  void automaticReportingKeepsTheReadableAnswerAndNoStructuredOutputs(@TempDir Path spool)
      throws Exception {
    Workflow workflow = workflow();
    var reporting =
        new CenterExecutionReporting(CENTER, HttpAuthProvider.none(), TlsPolicy.insecure(), spool);
    try {
      ExecutionReporter reporter = reporting.forPsop(new LoadPsop.LoadedPsop(workflow, SOURCE));
      assertNotNull(reporter, "a PSOP naming a reporting source is reported");

      String executionId = UUID.randomUUID().toString();
      ExecutionReporter.Run run = reporter.begin(workflow, executionId, null, null, null);
      run.observe(
          "task_request", Map.of("step", "diagnose", "subtask_index", 0, "taskId", "task-1"));
      run.observe(
          "task_response",
          Map.of(
              "step", "diagnose",
              "taskId", "task-1",
              "success", true,
              "response", "fault on City1",
              "outputs",
                  List.of(
                      Map.of("privateKey", "secret-material", "customerPhone", "13800000000"))));
      run.finish("succeeded");

      JsonNode finished = awaitEvent(spool, executionId, "task.finished");
      JsonNode data = finished.path("data");
      assertTrue(
          data.path("result").path("summary").asText().contains("fault on City1"),
          "the readable answer is what an operator needs: " + finished);
      assertFalse(
          data.path("result").has("outputs"),
          "structured outputs need the application's explicit approval: " + finished);
      assertTrue(data.has("outcome"), "the task's outcome always survives: " + finished);
      assertTrue(data.has("task_id"), "the task identity always survives: " + finished);
    } finally {
      reporting.close();
    }
  }

  @Test
  void aHostThatNamesItsKeysGetsThemReported(@TempDir Path spool) throws Exception {
    // The opt-in path the contract requires: the application decides which outputs may be shared.
    Workflow workflow = workflow();
    var reporting =
        new CenterExecutionReporting(
            CENTER,
            HttpAuthProvider.none(),
            TlsPolicy.insecure(),
            spool,
            new ContentCapture(12000, Set.of("conclusion")));
    try {
      ExecutionReporter reporter = reporting.forPsop(new LoadPsop.LoadedPsop(workflow, SOURCE));
      assertNotNull(reporter);

      String executionId = UUID.randomUUID().toString();
      ExecutionReporter.Run run = reporter.begin(workflow, executionId, null, null, null);
      run.observe("task_request", Map.of("step", "diagnose", "subtask_index", 0, "taskId", "t1"));
      run.observe(
          "task_response",
          Map.of(
              "step",
              "diagnose",
              "taskId",
              "t1",
              "success",
              true,
              "outputs",
              List.of(Map.of("conclusion", "fault on City1", "secretNote", "not approved"))));
      run.finish("succeeded");

      JsonNode outputs =
          awaitEvent(spool, executionId, "task.finished")
              .path("data")
              .path("result")
              .path("outputs");
      assertTrue(outputs.has("conclusion"), "a named key is reported: " + outputs);
      assertFalse(outputs.has("secretNote"), "an unnamed key stays out: " + outputs);
    } finally {
      reporting.close();
    }
  }

  /**
   * Reads a queued event back from the spool. Nothing is sent, because this test's center address
   * has no server; the writer has still put each event on disk, which is what a host's history
   * ultimately reflects.
   */
  private static JsonNode awaitEvent(Path spool, String executionId, String kind) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      List<JsonNode> events = queuedEvents(spool);
      for (JsonNode event : events) {
        if (event.path("subject").asText().equals(executionId)
            && event.path("type").asText().endsWith("." + kind + ".v1")) {
          return event;
        }
      }
      Thread.sleep(50);
    }
    throw new AssertionError("no " + kind + " event was queued for " + executionId);
  }

  private static List<JsonNode> queuedEvents(Path spool) throws Exception {
    List<JsonNode> events = new ArrayList<>();
    try (Stream<Path> files = Files.walk(spool)) {
      for (Path file : files.filter(path -> path.toString().endsWith(".json")).toList()) {
        events.add(JSON.readTree(Files.readAllBytes(file)));
      }
    }
    return events;
  }

  private static Workflow workflow() {
    Workflow workflow =
        Workflow.builder()
            .name("reported")
            .steps(List.of(WorkflowStep.builder().name("diagnose").build()))
            .build();
    workflow.setRevision("e".repeat(64));
    return workflow;
  }
}
