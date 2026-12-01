/*
 * Copyright (c) 2026 Huawei Technologies Co., Ltd.
 * All Rights Reserved.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.openan.workflow.engine.examples.agents;

import static dev.openan.workflow.engine.examples.testsupport.ExecutorTestHarness.contextWithMetadata;
import static dev.openan.workflow.engine.examples.testsupport.ExecutorTestHarness.emitter;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.openan.workflow.engine.examples.demo.SpnCasePrompts;
import dev.openan.workflow.engine.examples.testsupport.ExecutorTestHarness.RecordingEventQueue;
import dev.openan.workflow.engine.examples.testsupport.OfflineA2ATLlmClient;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The City2 diagnosis result is anchored to what its own OMC verified: when the LLM answer
 * contradicts the verified normal state, the deterministic verified result wins. The LLM endpoint
 * is a local loopback stub, never a real model.
 */
@Timeout(60)
class SpnDomainAgentCity2ExecutorTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @TempDir Path temp;

  private String previousEnv;
  private String previousLlmSwitch;
  private HttpServer llmStub;

  @BeforeEach
  void installOfflineProvider() {
    OfflineA2ATLlmClient.install();
    previousEnv = System.getProperty("a2at.env.path");
    previousLlmSwitch = System.getProperty("a2at.samples.llm.enabled");
  }

  @AfterEach
  void restoreStateAndStopStub() {
    if (previousEnv == null) System.clearProperty("a2at.env.path");
    else System.setProperty("a2at.env.path", previousEnv);
    if (previousLlmSwitch == null) System.clearProperty("a2at.samples.llm.enabled");
    else System.setProperty("a2at.samples.llm.enabled", previousLlmSwitch);
    if (llmStub != null) {
      llmStub.stop(0);
      llmStub = null;
    }
  }

  /** Starts an OpenAI-compatible stub that always answers with the given text. */
  private void startStubReplyingWith(String content) throws Exception {
    llmStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    llmStub.createContext(
        "/v1/chat/completions",
        exchange -> {
          try (exchange) {
            exchange.getRequestBody().readAllBytes();
            byte[] body =
                MAPPER.writeValueAsBytes(
                    Map.of(
                        "choices",
                        List.of(
                            Map.of(
                                "message", Map.of("content", content),
                                "finish_reason", "stop"))));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
          }
        });
    llmStub.start();
  }

  /** Copies the offline .env and points its chat-completions base URL at the local stub. */
  private Path envWithStubbedLlm() throws Exception {
    Path env = temp.resolve("city2-llm-stub.env");
    Files.copy(Path.of(OfflineA2ATLlmClient.envPath()), env, StandardCopyOption.REPLACE_EXISTING);
    List<String> lines = new ArrayList<>(Files.readAllLines(env));
    lines.removeIf(line -> line.startsWith("A2AT_LLM_BASE_URL="));
    lines.add("A2AT_LLM_BASE_URL=http://127.0.0.1:" + llmStub.getAddress().getPort());
    Files.write(env, lines, StandardCharsets.UTF_8);
    return env;
  }

  /** Exposes the protected business hook so the diagnosis text decision runs without a server. */
  private static final class Probe extends SpnDomainAgentCity2Executor {
    String diagnose(
        org.a2aproject.sdk.server.agentexecution.RequestContext ctx, SpnTaskInput input)
        throws Exception {
      RecordingEventQueue queue = new RecordingEventQueue();
      return executeBusiness(ctx, emitter(ctx, queue), input);
    }
  }

  // TC-ENG | aContradictoryLlmDiagnosisIsReplacedByTheVerifiedDeterministicResult
  //
  // 输入: LLM 输出与城市2已核验的正常状态矛盾（诊断结果：失败）
  // 预期输出: 采用确定性兜底结果（诊断结果：成功）
  // 断言点: 返回文本等于 NORMAL_DIAGNOSIS_RESULT
  // 防回归: 矛盾输出直接透传给业务方即失败
  @Test
  void aContradictoryLlmDiagnosisIsReplacedByTheVerifiedDeterministicResult() throws Exception {
    startStubReplyingWith("1. 诊断结果：失败\n2. 诊断结果详情：端口 DOWN\n3. 修复建议：抢修");
    Path env = envWithStubbedLlm();
    System.setProperty("a2at.env.path", env.toString());
    System.setProperty("a2at.samples.llm.enabled", "true");

    String contradicted =
        new Probe()
            .diagnose(
                contextWithMetadata(Map.of()),
                new SpnTaskInput(SpnCasePrompts.privateLineComplaintData()));

    assertTrue(
        contradicted.contains("诊断结果：成功") && contradicted.contains("城市2无需修复"),
        "the verified deterministic result must win over the contradictory LLM answer: "
            + contradicted);
  }

  // TC-ENG | anAgreeingLlmDiagnosisIsForwardedUnchanged
  //
  // 输入: LLM 输出与已核验状态一致（诊断结果：成功）
  // 预期输出: 原文透传，不被兜底替换
  // 断言点: 返回文本即 stub 文本
  // 防回归: 一致输出被误替换即失败
  @Test
  void anAgreeingLlmDiagnosisIsForwardedUnchanged() throws Exception {
    startStubReplyingWith("1. 诊断结果：成功\n2. 诊断结果详情：一切正常\n3. 修复建议：无需修复");
    Path env = envWithStubbedLlm();
    System.setProperty("a2at.env.path", env.toString());
    System.setProperty("a2at.samples.llm.enabled", "true");

    String agreed =
        new Probe()
            .diagnose(
                contextWithMetadata(Map.of()),
                new SpnTaskInput(SpnCasePrompts.privateLineComplaintData()));

    assertTrue(agreed.contains("一切正常"), "an agreeing answer passes through: " + agreed);
  }
}
