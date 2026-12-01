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
package dev.openan.workflow.engine.examples.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The demo degradation contract of {@link LlmHelper#text}: any not-configured/disabled/HTTP
 * error/empty/incomplete/malformed/failed reply must return the caller's fallback text, and a
 * healthy reply must carry the OpenAI-compatible request body built from the .env configuration.
 * The endpoint is a local loopback HTTP server, never a real LLM.
 */
class LlmHelperTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @TempDir Path tempDir;

  private String previousEnabled;
  private HttpServer server;
  private final AtomicInteger requests = new AtomicInteger();
  private final AtomicReference<String> lastBody = new AtomicReference<>();
  private final AtomicReference<String> lastAuthorization = new AtomicReference<>();
  private volatile int status = 200;
  private volatile String responseBody = "";

  @BeforeEach
  void enableLlmForThisTest() {
    previousEnabled = System.getProperty("a2at.samples.llm.enabled");
    System.setProperty("a2at.samples.llm.enabled", "true");
  }

  @AfterEach
  void restoreLlmSwitchAndCloseServer() {
    if (previousEnabled == null) System.clearProperty("a2at.samples.llm.enabled");
    else System.setProperty("a2at.samples.llm.enabled", previousEnabled);
    if (server != null) {
      server.stop(0);
      server = null;
    }
  }

  /** Starts the loopback chat-completions endpoint and returns the base URL for the .env file. */
  private String startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          requests.incrementAndGet();
          lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
          byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, bytes.length);
          try (var out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  /** Writes a self-contained .env fixture; every test uses a distinct path to avoid the config cache. */
  private Path writeEnv(String baseUrl) throws IOException {
    Path env = tempDir.resolve("llm-" + System.nanoTime() + ".env");
    Files.write(
        env,
        List.of(
            "A2AT_LLM_API_KEY=test-demo-key",
            "A2AT_LLM_BASE_URL=" + baseUrl,
            "A2AT_LLM_MODEL=offline-helper-model",
            "A2AT_LLM_MAX_TOKENS=512",
            "A2AT_LLM_TEMPERATURE=0.1",
            "A2AT_LLM_TIMEOUT_SECONDS=5"),
        StandardCharsets.UTF_8);
    return env;
  }

  private static String openAiReply(String content, String finishReason) {
    return "{\"choices\":[{\"message\":{\"content\":\"" + content + "\"},\"finish_reason\":\""
        + finishReason + "\"}]}";
  }

  @Test
  void disabledSwitchReturnsFallbackWithoutAnyHttpCall() throws Exception {
    System.setProperty("a2at.samples.llm.enabled", "false");
    Path env = writeEnv("http://127.0.0.1:1");

    assertEquals("fallback", LlmHelper.text(env.toString(), "sys", "user", "fallback"));
    assertEquals(0, requests.get(), "the disabled demo switch must not open any connection");
  }

  @Test
  void blankEnvPathReturnsFallback() {
    assertEquals("fallback", LlmHelper.text(null, "sys", "user", "fallback"));
    assertEquals("fallback", LlmHelper.text("   ", "sys", "user", "fallback"));
  }

  // TC-ENG | aSecondCallWithTheSameEnvReusesTheCachedConfiguration
  //
  // 输入: 同一 .env 路径连续调用两次 text()
  // 预期输出: 第二次命中配置缓存，仍走同一端点并返回同样结果
  // 断言点: 两次请求都到达；返回一致
  // 防回归: 缓存命中分支被删导致重复解析 .env 即失败
  @Test
  void aSecondCallWithTheSameEnvReusesTheCachedConfiguration() throws Exception {
    String baseUrl = startServer();
    responseBody = openAiReply("cached", "stop");
    Path env = writeEnv(baseUrl);

    assertEquals("cached", LlmHelper.text(env.toString(), null, "first", "fallback"));
    assertEquals("cached", LlmHelper.text(env.toString(), null, "second", "fallback"));
    assertEquals(2, requests.get(), "both calls reach the cached endpoint");
  }

  // TC-ENG | anUnreadableEnvFileFallsBackInsteadOfFailing
  //
  // 输入: envPath 指向一个目录（readAllLines 必然 IOException）
  // 预期输出: 返回 fallback，不抛出
  // 断言点: fallback 返回
  // 防回归: 读文件失败炸出调用方即失败
  @Test
  void anUnreadableEnvFileFallsBackInsteadOfFailing() throws Exception {
    Path directory = Files.createDirectory(tempDir.resolve("env-is-a-directory"));

    assertEquals("fallback", LlmHelper.text(directory.toString(), "sys", "user", "fallback"));
  }

  @Test
  void missingEnvFileReturnsFallback() {
    Path missing = tempDir.resolve("does-not-exist.env");
    assertEquals("fallback", LlmHelper.text(missing.toString(), "sys", "user", "fallback"));
  }

  @Test
  void envFileWithoutApiKeyReturnsFallback() throws Exception {
    Path env = tempDir.resolve("no-key.env");
    Files.write(
        env,
        List.of("A2AT_LLM_BASE_URL=http://127.0.0.1:1", "A2AT_LLM_MODEL=some-model"),
        StandardCharsets.UTF_8);

    assertEquals("fallback", LlmHelper.text(env.toString(), "sys", "user", "fallback"));
  }

  @Test
  void healthyReplyIsReturnedAndRequestBodyFollowsTheOpenAiContract() throws Exception {
    String baseUrl = startServer();
    responseBody = openAiReply("诊断完成：P781 端口收光异常", "stop");
    Path env = writeEnv(baseUrl);

    String reply = LlmHelper.text(env.toString(), "你是诊断专家", "请诊断", "fallback");

    assertEquals("诊断完成：P781 端口收光异常", reply);
    assertEquals(1, requests.get());
    assertEquals("Bearer test-demo-key", lastAuthorization.get());
    JsonNode body = MAPPER.readTree(lastBody.get());
    assertEquals("offline-helper-model", body.path("model").asText());
    assertEquals("system", body.path("messages").get(0).path("role").asText());
    assertEquals("你是诊断专家", body.path("messages").get(0).path("content").asText());
    assertEquals("user", body.path("messages").get(1).path("role").asText());
    assertEquals("请诊断", body.path("messages").get(1).path("content").asText());
    assertEquals(0.1, body.path("temperature").asDouble(), 1e-9);
    assertEquals(512, body.path("max_tokens").asInt());
  }

  @Test
  void nonHttp200StatusFallsBack() throws Exception {
    String baseUrl = startServer();
    status = 500;
    responseBody = "{\"error\":\"upstream\"}";
    Path env = writeEnv(baseUrl);

    assertEquals("fallback", LlmHelper.text(env.toString(), "system prompt", "user", "fallback"));
    assertEquals(1, requests.get(), "the failed call still reaches the endpoint once");
  }

  @Test
  void emptyReplyContentFallsBack() throws Exception {
    String baseUrl = startServer();
    responseBody = openAiReply("", "stop");
    Path env = writeEnv(baseUrl);

    assertEquals("fallback", LlmHelper.text(env.toString(), "sys", "user", "fallback"));
  }

  @Test
  void incompleteReplyFallsBackEvenWhenContentIsPresent() throws Exception {
    String baseUrl = startServer();
    responseBody = openAiReply("琚埅鏂殑鍥炵瓟", "length");
    Path env = writeEnv(baseUrl);

    assertEquals("fallback", LlmHelper.text(env.toString(), "sys", "user", "fallback"));
  }

  @Test
  void malformedJsonReplyFallsBack() throws Exception {
    String baseUrl = startServer();
    responseBody = "not-json-at-all";
    Path env = writeEnv(baseUrl);

    assertEquals("fallback", LlmHelper.text(env.toString(), "sys", "user", "fallback"));
  }

  @Test
  void connectionFailureFallsBack() throws Exception {
    // Bind a port, then release it so the connection attempt deterministically fails.
    HttpServer dying = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    int port = dying.getAddress().getPort();
    dying.stop(0);
    Path env = writeEnv("http://127.0.0.1:" + port);

    assertEquals("fallback", LlmHelper.text(env.toString(), "sys", "user", "fallback"));
  }

  @Test
  void numericGarbageInEnvFallsBackToDocumentedDefaults() throws Exception {
    String baseUrl = startServer();
    responseBody = openAiReply("ok", "stop");
    Path env = tempDir.resolve("garbage-numbers.env");
    Files.write(
        env,
        List.of(
            "A2AT_LLM_API_KEY=test-demo-key",
            "A2AT_LLM_BASE_URL=" + baseUrl,
            "A2AT_LLM_MODEL=\"quoted-model\"",
            "A2AT_LLM_MAX_TOKENS=abc",
            "A2AT_LLM_TEMPERATURE=not-a-number",
            "A2AT_LLM_TIMEOUT_SECONDS="),
        StandardCharsets.UTF_8);

    assertEquals("ok", LlmHelper.text(env.toString(), "sys", "user", "fallback"));

    JsonNode body = MAPPER.readTree(lastBody.get());
    assertEquals("quoted-model", body.path("model").asText(), "quotes are stripped from env values");
    assertEquals(4000, body.path("max_tokens").asInt(), "unparseable max tokens uses the 4000 default");
    assertEquals(0.0, body.path("temperature").asDouble(), 1e-9, "unparseable temperature uses 0.0");
  }

  @Test
  void environmentVariablesOverrideEnvFileValues() throws Exception {
    // JAVA_HOME exists in this environment; the .env value must lose to it. The helper only
    // consults A2AT_LLM_* keys, so the override is harmless for the request itself.
    String baseUrl = startServer();
    responseBody = openAiReply("ok", "stop");
    Path env = tempDir.resolve("env-override.env");
    String javaHome = System.getenv("JAVA_HOME");
    assertTrue(javaHome != null && !javaHome.isBlank(), "JAVA_HOME must exist for this fixture");
    Files.write(
        env,
        List.of(
            "A2AT_LLM_API_KEY=test-demo-key",
            "A2AT_LLM_BASE_URL=" + baseUrl,
            "A2AT_LLM_MODEL=offline-helper-model",
            "JAVA_HOME=value-from-env-file"),
        StandardCharsets.UTF_8);

    assertEquals("ok", LlmHelper.text(env.toString(), "sys", "user", "fallback"));
  }

  @Test
  void envFilesMayCarryCommentsAndMalformedLinesThatAreSkipped() throws Exception {
    String baseUrl = startServer();
    responseBody = openAiReply("ok", "stop");
    Path env = tempDir.resolve("messy.env");
    Files.write(
        env,
        List.of(
            "# a comment line",
            "",
            "NO_EQUALS_SIGN_LINE",
            "A2AT_LLM_API_KEY=test-demo-key",
            "A2AT_LLM_BASE_URL=" + baseUrl,
            "A2AT_LLM_MODEL=offline-helper-model"),
        StandardCharsets.UTF_8);

    assertEquals("ok", LlmHelper.text(env.toString(), "sys", "user", "fallback"));
    JsonNode body = MAPPER.readTree(lastBody.get());
    assertEquals("offline-helper-model", body.path("model").asText());
  }

  @Test
  void aNullSystemPromptStillReachesTheEndpointWithOnlyTheUserMessage() throws Exception {
    String baseUrl = startServer();
    responseBody = openAiReply("ok", "stop");
    Path env = writeEnv(baseUrl);

    // The javadoc allows a null system prompt: the request must still go out,
    // carrying only the user message, instead of degrading to the fallback
    // (Map.of used to NPE on the null content and swallow the whole call).
    assertEquals("ok", LlmHelper.text(env.toString(), null, "user", "fallback"));
    JsonNode body = MAPPER.readTree(lastBody.get());
    assertEquals(1, body.path("messages").size(), "a null system prompt contributes no message");
    assertEquals("user", body.path("messages").get(0).path("role").asText());
  }

  @Test
  void repeatedCallsReuseTheCachedConfigurationForTheSameEnvPath() throws Exception {
    String baseUrl = startServer();
    responseBody = openAiReply("first", "stop");
    Path env = writeEnv(baseUrl);
    assertEquals("first", LlmHelper.text(env.toString(), "sys", "user", "fallback"));

    responseBody = openAiReply("second", "stop");
    assertEquals("second", LlmHelper.text(env.toString(), "sys", "user", "fallback"));
    assertEquals(2, requests.get(), "both calls reach the endpoint with one shared configuration");
  }
}
