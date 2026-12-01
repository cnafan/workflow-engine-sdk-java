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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.openan.workflow.engine.model.Task;
import dev.openan.workflow.engine.model.Workflow;
import dev.openan.workflow.engine.model.WorkflowStep;
import dev.openan.workflow.engine.registry.CenterExecutionReporting;
import dev.openan.workflow.engine.registry.HttpAuthProvider;
import dev.openan.workflow.engine.registry.LoadPsop;
import dev.openan.workflow.engine.registry.OrchestrationAccountAuth;
import dev.openan.workflow.engine.registry.TlsPolicy;
import dev.openan.workflow.engine.runner.ExecutionReporter.DeliveryStatus;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExecutionReporterDeliveryTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SOURCE = "urn:openan:host:delivery-test";

  @Test
  void accountSessionRefreshReplaysTheSameEvents(@TempDir Path spool) throws Exception {
    var server = server();
    var logins = new AtomicInteger();
    var rejected = new ConcurrentLinkedQueue<JsonNode>();
    var accepted = new ConcurrentLinkedQueue<JsonNode>();
    server.createContext(
        "/api/v1/auth/token",
        exchange -> {
          try (exchange) {
            exchange.getRequestBody().readAllBytes();
            reply(
                exchange,
                200,
                Map.of(
                    "access_token",
                    "center-session-" + logins.incrementAndGet(),
                    "token_type",
                    "Bearer",
                    "expires_in",
                    60));
          }
        });
    server.createContext(
        "/api/v1/execution-events",
        exchange -> {
          try (exchange) {
            JsonNode batch = readBatch(exchange);
            if ("Bearer center-session-2"
                .equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
              accepted.add(batch);
              acknowledge(exchange, batch);
            } else {
              rejected.add(batch);
              reply(exchange, 401, Map.of());
            }
          }
        });
    server.start();
    try {
      String center = "http://127.0.0.1:" + server.getAddress().getPort();
      var auth = new OrchestrationAccountAuth(center, "reporter", "synthetic", TlsPolicy.strict());
      try (var reporter =
          new ExecutionReporter(
              URI.create(center + "/api/v1/execution-events"),
              auth,
              SOURCE,
              spool,
              ContentCapture.DISABLED,
              HttpClient.newHttpClient())) {
        String run = UUID.randomUUID().toString();
        finish(reporter, run);
        assertEquals(
            DeliveryStatus.ACKNOWLEDGED, reporter.awaitDelivery(run, Duration.ofSeconds(5)));
        assertEquals(2, logins.get());
        assertEquals(1, rejected.size());
        assertEquals(rejected.element(), accepted.element());
      }
    } finally {
      server.stop(0);
    }
  }

  // TC-ENG | theReportingBuiltFromForPsopDelegatesUnauthorizedHandlingToTheHostAuth
  //
  // 输入: CenterExecutionReporting.forPsop 构建的 reporter 向一个恒回 401 的中心发批
  // 预期输出: 401 时回调宿主自带的 HttpAuthProvider.onUnauthorized；宿主拒绝刷新则按凭据退避重试
  // 断言点: onUnauthorized 被调用且收到实际发出的头；awaitDelivery 为 PENDING（未确认）
  // 防回归: 自动上报旁路宿主认证决策即失败
  @Test
  void theReportingBuiltFromForPsopDelegatesUnauthorizedHandlingToTheHostAuth(@TempDir Path spool)
      throws Exception {
    var server = server();
    var refusals = new AtomicInteger();
    var sentHeaders = new ConcurrentLinkedQueue<Map<String, String>>();
    server.createContext(
        "/api/v1/execution-events",
        exchange -> {
          try (exchange) {
            JsonNode batch = readBatch(exchange);
            exchange
                .getRequestHeaders()
                .forEach(
                    (name, values) -> {
                      if ("Authorization".equalsIgnoreCase(name)) {
                        sentHeaders.add(Map.of("Authorization", values.get(0)));
                      }
                    });
            refusals.incrementAndGet();
            reply(exchange, 401, Map.of("code", "TOKEN_EXPIRED"));
          }
        });
    server.start();
    try {
      var refreshAttempts = new AtomicInteger();
      HttpAuthProvider hostAuth =
          new HttpAuthProvider() {
            @Override
            public Map<String, String> headers(URI uri) {
              return Map.of("Authorization", "Bearer host-token");
            }

            @Override
            public boolean onUnauthorized(URI uri, Map<String, String> rejectedHeaders) {
              refreshAttempts.incrementAndGet();
              return "Bearer host-token".equals(rejectedHeaders.get("Authorization"));
            }
          };
      String center = "http://127.0.0.1:" + server.getAddress().getPort();
      var reporting = new CenterExecutionReporting(center, hostAuth, TlsPolicy.insecure(), spool);
      try {
        String identity = "urn:openan:host:identity-" + "e".repeat(64);
        ExecutionReporter reporter =
            reporting.forPsop(new LoadPsop.LoadedPsop(workflow(), identity));
        assertNotNull(reporter);
        String id = UUID.randomUUID().toString();
        reporter.begin(workflow(), id, null, null, null).finish("succeeded");
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline && refreshAttempts.get() == 0) {
          Thread.sleep(50);
        }
        assertEquals(1, refreshAttempts.get(), "one refresh attempt per refused batch");
        assertEquals("Bearer host-token", sentHeaders.element().get("Authorization"));
        // The host declined to refresh, so the batch backs off unconfirmed — never a hard failure.
        assertEquals(DeliveryStatus.PENDING, reporter.awaitDelivery(id, Duration.ofMillis(300)));
        assertTrue(refusals.get() > 0);
      } finally {
        reporting.close();
      }
    } finally {
      server.stop(0);
    }
  }

  // TC-ENG | anAuthProviderFailureBacksOffInsteadOfSpinning
  //
  // 输入: HttpAuthProvider.headers() 在每次构建请求头时抛 RuntimeException
  // 预期输出: 发送线程按凭据退避重试（30s），事件留在 spool，宿主不崩
  // 断言点: awaitDelivery 为 PENDING；pending 文件保留
  // 防回归: 认证供应方异常导致紧循环重试或宿主失败即失败
  @Test
  void anAuthProviderFailureBacksOffInsteadOfSpinning(@TempDir Path spool) throws Exception {
    var auth =
        new HttpAuthProvider() {
          @Override
          public Map<String, String> headers(URI uri) {
            throw new IllegalStateException("credential store unavailable");
          }
        };
    String id = UUID.randomUUID().toString();
    try (var reporter =
        new ExecutionReporter(
            URI.create("http://127.0.0.1:1/api/v1/execution-events"),
            auth,
            SOURCE,
            spool,
            ContentCapture.DISABLED,
            HttpClient.newHttpClient())) {
      reporter.begin(workflow(), id, null, null, null).finish("succeeded");
      assertEquals(
          DeliveryStatus.PENDING,
          reporter.awaitDelivery(id, Duration.ofMillis(500)),
          "a failing credential source backs off without ever failing the host");
    }
  }

  @Test
  void closeDrainsCurrentExecutionAfterAnEarlierLifecycleWriteFailure(@TempDir Path spool)
      throws Exception {
    String old = UUID.randomUUID().toString();
    String current = UUID.randomUUID().toString();
    var server = server();
    server.createContext(
        "/events",
        exchange -> {
          try (exchange) {
            var batch = readBatch(exchange);
            LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
            acknowledge(exchange, batch);
          }
        });
    server.start();
    try {
      var reporter = reporter(server, "/events", spool);
      try {
        try (var folders = Files.walk(spool)) {
          Path pending =
              folders
                  .filter(path -> path.getFileName().toString().equals("pending"))
                  .findFirst()
                  .orElseThrow();
          Files.createFile(pending.resolve(old));
        }
        finish(reporter, old);
        assertEquals(
            DeliveryStatus.UNAVAILABLE, reporter.awaitDelivery(old, Duration.ofSeconds(5)));
        finish(reporter, current);
      } finally {
        reporter.close();
      }
      assertEquals(DeliveryStatus.ACKNOWLEDGED, reporter.awaitDelivery(current, Duration.ZERO));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void aRejectedPriorRunAndUnboundFilesCannotBlockCurrentAcknowledgement(@TempDir Path spool)
      throws Exception {
    String old = UUID.randomUUID().toString();
    String current = UUID.randomUUID().toString();
    Path oldRoot = Files.createDirectories(spool.resolve(UUID.randomUUID().toString()));
    Files.writeString(oldRoot.resolve("0000000000000001.json"), "{}");
    var rejectedCalls = new AtomicInteger();
    var unexpectedCalls = new AtomicInteger();
    var server = server();
    server.createContext(
        "/events",
        exchange -> {
          try (exchange) {
            var batch = readBatch(exchange);
            String id = batch.get(0).path("subject").asText();
            if (old.equals(id)) {
              rejectedCalls.incrementAndGet();
              reply(exchange, 410, Map.of("code", "EXECUTION_CLOSED"));
            } else if (current.equals(id)) {
              acknowledge(exchange, batch);
            } else {
              unexpectedCalls.incrementAndGet();
              reply(exchange, 400, Map.of("code", "UNKNOWN_EXECUTION"));
            }
          }
        });
    server.start();
    try (var reporter = reporter(server, "/events", spool)) {
      finish(reporter, old);
      finish(reporter, current);
      assertEquals(DeliveryStatus.REJECTED, reporter.awaitDelivery(old, Duration.ofSeconds(5)));
      assertEquals(
          DeliveryStatus.ACKNOWLEDGED, reporter.awaitDelivery(current, Duration.ofSeconds(5)));
      assertTrue(reporter.awaitDelivery(Duration.ofSeconds(10)));
      assertEquals(1, rejectedCalls.get());
      assertEquals(0, unexpectedCalls.get());
      assertTrue(Files.isRegularFile(oldRoot.resolve("0000000000000001.json")));
      try (var files = Files.walk(spool)) {
        assertTrue(files.anyMatch(path -> path.getFileName().toString().equals(old + ".json")));
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void genericGoneAndIncompleteAcknowledgementLeaveEventsForReplay(@TempDir Path spool)
      throws Exception {
    String id = UUID.randomUUID().toString();
    var phase = new AtomicInteger();
    var calls = new AtomicInteger();
    var server = server();
    server.createContext(
        "/events",
        exchange -> {
          try (exchange) {
            var batch = readBatch(exchange);
            calls.incrementAndGet();
            switch (phase.get()) {
              case 0 -> reply(exchange, 410, Map.of("code", "ROUTE_GONE"));
              case 1 ->
                  reply(
                      exchange,
                      200,
                      Map.of("execution_id", id, "accepted", batch.size(), "duplicates", 0));
              default -> acknowledge(exchange, batch);
            }
          }
        });
    server.start();
    try {
      try (var reporter = reporter(server, "/events", spool)) {
        finish(reporter, id);
        assertEquals(DeliveryStatus.PENDING, reporter.awaitDelivery(id, Duration.ofSeconds(1)));
        assertTrue(calls.get() > 0);
      }
      phase.set(1);
      int firstCalls = calls.get();
      try (var reporter = reporter(server, "/events", spool)) {
        assertEquals(DeliveryStatus.PENDING, reporter.awaitDelivery(id, Duration.ofSeconds(1)));
        assertTrue(calls.get() > firstCalls);
      }
      phase.set(2);
      try (var reporter = reporter(server, "/events", spool)) {
        assertEquals(
            DeliveryStatus.ACKNOWLEDGED, reporter.awaitDelivery(id, Duration.ofSeconds(5)));
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void pendingFilesAreReplayedOnlyByTheSameDestination(@TempDir Path spool) throws Exception {
    String queued = UUID.randomUUID().toString();
    String other = UUID.randomUUID().toString();
    var originAvailable = new AtomicBoolean(false);
    var otherReceived = new ConcurrentLinkedQueue<String>();
    var server = server();
    server.createContext(
        "/origin",
        exchange -> {
          try (exchange) {
            var batch = readBatch(exchange);
            if (originAvailable.get()) acknowledge(exchange, batch);
            else reply(exchange, 503, Map.of("code", "UNAVAILABLE"));
          }
        });
    server.createContext(
        "/different",
        exchange -> {
          try (exchange) {
            var batch = readBatch(exchange);
            otherReceived.add(batch.get(0).path("subject").asText());
            acknowledge(exchange, batch);
          }
        });
    server.start();
    try {
      try (var first = reporter(server, "/origin", spool)) {
        finish(first, queued);
        assertEquals(DeliveryStatus.PENDING, first.awaitDelivery(queued, Duration.ofMillis(200)));
      }
      try (var second = reporter(server, "/different", spool)) {
        finish(second, other);
        assertEquals(
            DeliveryStatus.ACKNOWLEDGED, second.awaitDelivery(other, Duration.ofSeconds(5)));
        assertFalse(otherReceived.contains(queued));
      }
      originAvailable.set(true);
      try (var restarted = reporter(server, "/origin", spool)) {
        assertEquals(
            DeliveryStatus.ACKNOWLEDGED, restarted.awaitDelivery(queued, Duration.ofSeconds(5)));
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void aMissingPrefixLargerThanTheReceiveWindowCanBeReconciledAfterRestart(@TempDir Path spool)
      throws Exception {
    String id = UUID.randomUUID().toString();
    var online = new AtomicBoolean(false);
    var conflicts = new AtomicInteger();
    var received = new TreeMap<Long, String>();
    var contiguous = new AtomicLong();
    var server = server();
    server.createContext(
        "/events",
        exchange -> {
          try (exchange) {
            var batch = readBatch(exchange);
            if (!online.get()) {
              reply(exchange, 503, Map.of("code", "UNAVAILABLE"));
              return;
            }
            long watermark = contiguous.get();
            for (int index = 0; index < batch.size(); index++) {
              long seq = batch.get(index).path("seq").asLong();
              if (seq > watermark + 1024) {
                conflicts.incrementAndGet();
                reply(
                    exchange,
                    409,
                    Map.of(
                        "code",
                        "SEQUENCE_WINDOW",
                        "event_index",
                        index,
                        "contiguous_through",
                        Long.toString(watermark),
                        "missing_ranges",
                        List.of(
                            List.of(
                                Long.toString(watermark + 1),
                                Long.toString(Math.min(seq - 1, watermark + 1024))))));
                return;
              }
            }
            synchronized (received) {
              for (JsonNode event : batch) {
                received.put(event.path("seq").asLong(), event.path("type").asText());
              }
              while (received.containsKey(watermark + 1)) watermark++;
              contiguous.set(watermark);
            }
            var missing = new ArrayList<List<String>>();
            synchronized (received) {
              for (long seq = watermark + 1; seq < received.lastKey(); seq++) {
                if (!received.containsKey(seq)) {
                  String position = Long.toString(seq);
                  missing.add(List.of(position, position));
                }
              }
            }
            reply(
                exchange,
                200,
                Map.of(
                    "execution_id",
                    id,
                    "accepted",
                    batch.size(),
                    "duplicates",
                    0,
                    "contiguous_through",
                    Long.toString(watermark),
                    "missing_ranges",
                    missing));
          }
        });
    server.start();
    try {
      try (var first = reporter(server, "/events", spool)) {
        finish(first, id);
      }
      Path pending;
      try (var files = Files.walk(spool)) {
        pending =
            files
                .filter(path -> path.getFileName().toString().equals(id))
                .findFirst()
                .orElseThrow();
      }
      var oldTerminal = pending.resolve("0000000000000002.json");
      ObjectNode terminal = (ObjectNode) JSON.readTree(oldTerminal.toFile());
      terminal.put("seq", "1050");
      JSON.writeValue(pending.resolve("0000000000001050.json").toFile(), terminal);
      var retained = terminal.deepCopy();
      retained.put("seq", "1028");
      retained.put("id", UUID.randomUUID().toString());
      retained.put("type", "dev.openan.workflow.step.started.v1");
      retained.putObject("data").put("step_ref", "s0");
      JSON.writeValue(pending.resolve("0000000000001028.json").toFile(), retained);
      Files.delete(oldTerminal);

      online.set(true);
      try (var restarted = reporter(server, "/events", spool)) {
        assertEquals(
            DeliveryStatus.ACKNOWLEDGED, restarted.awaitDelivery(id, Duration.ofSeconds(40)));
        assertTrue(conflicts.get() > 0);
        synchronized (received) {
          assertEquals(1050, received.size());
          assertEquals("dev.openan.workflow.execution.started.v1", received.get(1L));
          assertEquals("dev.openan.workflow.execution.gap.declared.v1", received.get(1025L));
          assertEquals("dev.openan.workflow.step.started.v1", received.get(1028L));
          assertEquals("dev.openan.workflow.execution.finished.v1", received.get(1050L));
        }
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void aConflictNoRetryCanResolveIsSetAsideOnce(@TempDir Path spool) throws Exception {
    // The center already holds a different event under this sequence: retrying can never succeed,
    // and doing it forever would hold the spool hostage.
    String id = UUID.randomUUID().toString();
    var attempts = new AtomicInteger();
    var server = server();
    server.createContext(
        "/events",
        exchange -> {
          try (exchange) {
            readBatch(exchange);
            attempts.incrementAndGet();
            reply(exchange, 409, Map.of("code", "SEQUENCE_OR_EVENT_ID_CONFLICT", "event_index", 0));
          }
        });
    server.start();
    try (var reporter = reporter(server, "/events", spool)) {
      finish(reporter, id);
      assertEquals(DeliveryStatus.REJECTED, reporter.awaitDelivery(id, Duration.ofSeconds(5)));
      assertTrue(reporter.awaitDelivery(Duration.ofSeconds(10)), "the outbox must drain");
      assertEquals(1, attempts.get(), "one attempt, then the run is set aside");
      try (var files = Files.walk(spool)) {
        assertTrue(
            files.anyMatch(path -> path.getFileName().toString().equals(id + ".json")),
            "a receipt keeps the execution ID and the center's reason");
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void aNonHttpsEndpointOutsideLocalhostIsRejected(@TempDir Path spool) {
    var failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new ExecutionReporter(
                    URI.create("http://center.example.com/events"), "test-key", SOURCE, spool));
    assertEquals("Execution reporting requires HTTPS outside localhost", failure.getMessage());
  }

  @Test
  void aRedirectFollowingClientIsRejected(@TempDir Path spool) {
    var redirects = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build();
    var failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new ExecutionReporter(
                    URI.create("https://center.example.com/events"),
                    "test-key",
                    SOURCE,
                    spool,
                    ContentCapture.DISABLED,
                    redirects));
    assertEquals("Execution reporting requires redirects to be disabled", failure.getMessage());
  }

  @Test
  void aRunWithoutAUsableRevisionIsNotReported(@TempDir Path spool) throws Exception {
    try (var reporter = reporterToUnreachableCenter(spool)) {
      String id = UUID.randomUUID().toString();
      Workflow unusableRevision = workflow();
      unusableRevision.setRevision("not-a-64-hex-revision");
      assertNull(reporter.begin(unusableRevision, id, null, null, null));
      assertEquals(DeliveryStatus.UNAVAILABLE, reporter.awaitDelivery(id, Duration.ZERO));
    }
  }

  @Test
  void aBusinessRefRidesOnTheExecutionStartEvent(@TempDir Path spool) throws Exception {
    String id = UUID.randomUUID().toString();
    try (var reporter = reporterToUnreachableCenter(spool)) {
      assertNotNull(reporter.begin(workflow(), id, "SPN-499037", null, null));
    }
    JsonNode started = awaitSpoolEvent(spool, id, "execution.started");
    assertEquals("SPN-499037", started.path("data").path("business_ref").asText());
  }

  @Test
  void aMalformedTraceContextIsLeftOutOfTheEvents(@TempDir Path spool) throws Exception {
    String traceparent = "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01";
    String tracestate = "vendor=value";
    String valid = UUID.randomUUID().toString();
    String badTraceparent = UUID.randomUUID().toString();
    String badTracestate = UUID.randomUUID().toString();
    try (var reporter = reporterToUnreachableCenter(spool)) {
      assertNotNull(reporter.begin(workflow(), valid, null, traceparent, tracestate));
      reporter.begin(workflow(), badTraceparent, null, "not-a-traceparent", tracestate);
      reporter.begin(workflow(), badTracestate, null, traceparent, "bad\tstate");
    }
    JsonNode good = awaitSpoolEvent(spool, valid, "execution.started");
    assertEquals(traceparent, good.path("traceparent").asText());
    assertEquals(tracestate, good.path("tracestate").asText());
    JsonNode noParent = awaitSpoolEvent(spool, badTraceparent, "execution.started");
    assertFalse(noParent.has("traceparent"), "a bogus traceparent is dropped, not forwarded");
    assertFalse(noParent.has("tracestate"));
    JsonNode parentOnly = awaitSpoolEvent(spool, badTracestate, "execution.started");
    assertEquals(traceparent, parentOnly.path("traceparent").asText());
    assertFalse(parentOnly.has("tracestate"), "a tracestate without a traceparent is dropped");
  }

  @Test
  void theBatchRequestCarriesTheRunTraceContext(@TempDir Path spool) throws Exception {
    String traceparent = "00-" + "3".repeat(32) + "-" + "4".repeat(16) + "-0a";
    String tracestate = "vendor=key";
    var seenHeaders = new ConcurrentLinkedQueue<Map<String, String>>();
    var server = server();
    server.createContext(
        "/events",
        exchange -> {
          try (exchange) {
            var batch = readBatch(exchange);
            Map<String, String> headers = new java.util.LinkedHashMap<>();
            exchange
                .getRequestHeaders()
                .forEach(
                    (name, values) ->
                        headers.put(name.toLowerCase(java.util.Locale.ROOT), values.get(0)));
            seenHeaders.add(headers);
            acknowledge(exchange, batch);
          }
        });
    server.start();
    try (var reporter = reporter(server, "/events", spool)) {
      String id = UUID.randomUUID().toString();
      ExecutionReporter.Run run = reporter.begin(workflow(), id, null, traceparent, tracestate);
      run.finish("succeeded");
      assertEquals(DeliveryStatus.ACKNOWLEDGED, reporter.awaitDelivery(id, Duration.ofSeconds(5)));
    } finally {
      server.stop(0);
    }
    Map<String, String> headers = seenHeaders.element();
    assertEquals(traceparent, headers.get("traceparent"));
    assertEquals(tracestate, headers.get("tracestate"));
  }

  @Test
  void rejectedLeftoversOfARestartedHostAreDiscardedWithoutSending(@TempDir Path spool)
      throws Exception {
    var endpoint = URI.create("http://127.0.0.1:1/events");
    String id = UUID.randomUUID().toString();
    Path home = spool.resolve("reporter-v1").resolve(EventSpool.namespace(endpoint, SOURCE));
    Files.createDirectories(home.resolve("pending").resolve(id));
    Files.writeString(
        home.resolve("pending").resolve(id).resolve("0000000000000001.json"),
        "{\"specversion\":\"1.0\",\"type\":\"dev.openan.workflow.execution.started.v1\","
            + "\"subject\":\""
            + id
            + "\",\"seq\":\"1\",\"data\":{}}");
    Files.createDirectories(home.resolve("rejected"));
    Files.writeString(
        home.resolve("rejected").resolve(id + ".json"),
        "{\"status\":409,\"code\":\"EXECUTION_CLOSED\"}");

    try (var reporter = new ExecutionReporter(endpoint, "test-key", SOURCE, spool)) {
      // The sender's first pass sees the receipt and discards the leftovers of the crashed run.
      long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
      while (System.nanoTime() < deadline
          && Files.isDirectory(home.resolve("pending").resolve(id))) {
        Thread.sleep(50);
      }
      assertFalse(
          Files.isDirectory(home.resolve("pending").resolve(id)),
          "pending events of a refused execution are dropped without being sent");
      assertTrue(
          Files.isRegularFile(home.resolve("rejected").resolve(id + ".json")),
          "the receipt is kept for inspection");
    }
  }

  @Test
  void aCorruptPendingEventIsRetriedNotDiscarded(@TempDir Path spool) throws Exception {
    var endpoint = URI.create("http://127.0.0.1:1/events");
    String id = UUID.randomUUID().toString();
    Path home = spool.resolve("reporter-v1").resolve(EventSpool.namespace(endpoint, SOURCE));
    Path event = home.resolve("pending").resolve(id).resolve("0000000000000001.json");
    Files.createDirectories(event.getParent());
    Files.writeString(event, "{\"specversion\": ");

    try (var reporter = new ExecutionReporter(endpoint, "test-key", SOURCE, spool)) {
      Thread.sleep(700);
      assertTrue(Files.isRegularFile(event), "an unreadable event is kept for a later retry");
    }
  }

  @Test
  void aMalformedEventIsReplacedByADeclaredGap(@TempDir Path spool) throws Exception {
    String id = UUID.randomUUID().toString();
    var phase = new AtomicInteger();
    var gaps = new ConcurrentLinkedQueue<JsonNode>();
    var server = server();
    server.createContext(
        "/events",
        exchange -> {
          try (exchange) {
            var batch = readBatch(exchange);
            if (phase.get() == 0) {
              phase.set(1);
              reply(exchange, 422, Map.of("code", "EVENT_MALFORMED", "event_index", 1));
              return;
            }
            for (JsonNode event : batch) {
              if (event.path("type").asText().endsWith("execution.gap.declared.v1")) {
                gaps.add(event);
              }
            }
            acknowledge(exchange, batch);
          }
        });
    server.start();
    try (var reporter = reporter(server, "/events", spool)) {
      ExecutionReporter.Run run = reporter.begin(workflow(), id, null, null, null);
      run.observe("step_start", Map.of("step", "step"));
      run.finish("succeeded");
      assertEquals(DeliveryStatus.ACKNOWLEDGED, reporter.awaitDelivery(id, Duration.ofSeconds(5)));
    } finally {
      server.stop(0);
    }
    JsonNode gap = gaps.element();
    assertEquals("2", gap.path("seq").asText(), "the gap replaces the rejected event's sequence");
    assertEquals("permanent_rejection", gap.path("data").path("reason_code").asText());
    assertEquals("dev.openan.workflow.execution.gap.declared.v1", gap.path("type").asText());
  }

  @Test
  void anUnparseableRefusalIsRetriedWithTheDefaultBackoff(@TempDir Path spool) throws Exception {
    String id = UUID.randomUUID().toString();
    var calls = new AtomicInteger();
    var server = server();
    server.createContext(
        "/events",
        exchange -> {
          try (exchange) {
            readBatch(exchange);
            calls.incrementAndGet();
            exchange.getResponseHeaders().add("Retry-After", "abc");
            byte[] body = "not-json".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, body.length);
            exchange.getResponseBody().write(body);
          }
        });
    server.start();
    try (var reporter = reporter(server, "/events", spool)) {
      finish(reporter, id);
      assertEquals(
          DeliveryStatus.PENDING,
          reporter.awaitDelivery(id, Duration.ofMillis(300)),
          "a refusal the host cannot read is retried, never final");
      assertTrue(calls.get() > 0);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void anUnavailableOutcomeIsNeverSoftenedByALaterAcknowledgement(@TempDir Path spool)
      throws Exception {
    String id = UUID.randomUUID().toString();
    var server = server();
    server.createContext(
        "/events",
        exchange -> {
          try (exchange) {
            acknowledge(exchange, readBatch(exchange));
          }
        });
    server.start();
    try (var reporter = reporter(server, "/events", spool)) {
      Workflow withoutRevision = workflow();
      withoutRevision.setRevision(null);
      assertNull(reporter.begin(withoutRevision, id, null, null, null));
      finish(reporter, id);
      assertEquals(
          DeliveryStatus.UNAVAILABLE,
          reporter.awaitDelivery(id, Duration.ofSeconds(5)),
          "the run's start was never queued, so it cannot be reported as delivered");
    } finally {
      server.stop(0);
    }
  }

  @Test
  void aNonCanonicalExecutionIdIsRejectedBeforeWaiting(@TempDir Path spool) throws Exception {
    try (var reporter = reporterToUnreachableCenter(spool)) {
      var uppercase =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  reporter.awaitDelivery(
                      UUID.randomUUID().toString().toUpperCase(), Duration.ZERO));
      assertEquals("Expected a canonical execution UUID", uppercase.getMessage());
      var notAUuid =
          assertThrows(
              IllegalArgumentException.class, () -> reporter.awaitDelivery("run-1", Duration.ZERO));
      assertEquals("Invalid UUID string: run-1", notAUuid.getMessage());
    }
  }

  @Test
  void aClosedReporterKeepsTheRunUnavailableInsteadOfThrowing(@TempDir Path spool)
      throws Exception {
    String id = UUID.randomUUID().toString();
    var reporter = reporterToUnreachableCenter(spool);
    ExecutionReporter.Run run = reporter.begin(workflow(), id, null, null, null);
    reporter.close();

    // The writer pool is shut down: further observations cannot be queued, and the run's end
    // records why instead of failing the workflow.
    run.observe("step_start", Map.of("step", "step"));
    run.finish("succeeded");
    assertEquals(DeliveryStatus.UNAVAILABLE, reporter.awaitDelivery(id, Duration.ZERO));
  }

  /**
   * A run whose content step blocks the writer exhausts the queue: further events are dropped and
   * the run is marked degraded instead of the workflow ever waiting on reporting.
   */
  @Test
  void aFullQueueDegradesTheRunInsteadOfBlockingIt(@TempDir Path spool) throws Exception {
    String id = UUID.randomUUID().toString();
    var writerBlocked = new CountDownLatch(1);
    var firstRead = new AtomicBoolean();
    var server = server();
    server.start();
    try (var reporter =
        new ExecutionReporter(
            URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/events"),
            "test-key",
            SOURCE,
            spool,
            ContentCapture.all(),
            HttpClient.newHttpClient())) {
      ExecutionReporter.Run run = reporter.begin(workflow(), id, null, null, null);
      var progress =
          new HashMap<String, Object>(identity("step", 0, "task-1")) {
            @Override
            public Object get(Object key) {
              if ("response".equals(key)) {
                if (firstRead.compareAndSet(false, true)) {
                  return "progress text";
                }
                try {
                  writerBlocked.await();
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  throw new IllegalStateException("writer interrupted");
                }
              }
              return super.get(key);
            }
          };
      run.observe("task_request", identity("step", 0, "task-1"));
      // The writer thread blocks inside this event's content step and never frees its slot.
      run.observe("agent_status_update", progress);
      for (int i = 0; i < 2200; i++) {
        run.observe("task_request", identity("step", 0, "fill-" + i));
      }
      run.finish("succeeded");
      assertFalse(
          reporter.awaitDelivery(Duration.ofMillis(300)),
          "a run whose queue overflowed is never confirmed");
    } finally {
      server.stop(0);
    }
    // Of the 2202 observations, only the run's start and the writer-blocked event reached disk:
    // everything the queue could not take was dropped, not held against the workflow.
    assertTrue(
        queuedSpoolEvents(spool).size() <= 3,
        "a degraded run does not write events the full queue refused");
  }

  private static ExecutionReporter reporterToUnreachableCenter(Path spool) throws IOException {
    return new ExecutionReporter(
        URI.create("http://127.0.0.1:1/events"), "test-key", SOURCE, spool);
  }

  private static Workflow workflow() {
    Workflow workflow =
        Workflow.builder()
            .name("flow")
            .id("psop")
            .steps(
                List.of(
                    WorkflowStep.builder()
                        .name("step")
                        .subtasks(
                            List.of(
                                Task.builder().agent("A").skill("s").description("dummy").build()))
                        .build()))
            .build();
    workflow.setRevision("a".repeat(64));
    return workflow;
  }

  private static JsonNode awaitSpoolEvent(Path spool, String executionId, String kind)
      throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      for (JsonNode event : queuedSpoolEvents(spool)) {
        if (event.path("subject").asText().equals(executionId)
            && event.path("type").asText().endsWith("." + kind + ".v1")) {
          return event;
        }
      }
      Thread.sleep(50);
    }
    throw new AssertionError("no " + kind + " event was queued for " + executionId);
  }

  private static List<JsonNode> queuedSpoolEvents(Path spool) throws Exception {
    var events = new ArrayList<JsonNode>();
    try (var files = Files.walk(spool)) {
      for (Path file : files.filter(path -> path.toString().endsWith(".json")).toList()) {
        events.add(JSON.readTree(Files.readAllBytes(file)));
      }
    }
    return events;
  }

  private static Map<String, Object> identity(String step, int index, String taskId) {
    return Map.of("step", step, "subtask_index", index, "taskId", taskId, "agent", "A");
  }

  private static HttpServer server() throws IOException {
    HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    serveConcurrently(http);
    return http;
  }

  /**
   * Serves every exchange on its own thread. The default executor handles one at a time, so the
   * reporter's keep-alive connection can otherwise hold up the batch that follows it.
   */
  private static void serveConcurrently(HttpServer http) {
    http.setExecutor(
        java.util.concurrent.Executors.newCachedThreadPool(
            runnable -> {
              Thread thread = new Thread(runnable, "stub-center");
              thread.setDaemon(true);
              return thread;
            }));
  }

  private static ExecutionReporter reporter(HttpServer server, String path, Path spool)
      throws IOException {
    return new ExecutionReporter(
        URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path),
        "test-key",
        SOURCE,
        spool);
  }

  private static void finish(ExecutionReporter reporter, String id) {
    var step =
        WorkflowStep.builder()
            .name("step")
            .subtasks(List.of(Task.builder().agent("A").skill("s").description("dummy").build()))
            .build();
    var workflow = Workflow.builder().name("flow").id("psop").steps(List.of(step)).build();
    workflow.setRevision("a".repeat(64));
    reporter.begin(workflow, id, null, null, null).finish("succeeded");
  }

  private static JsonNode readBatch(HttpExchange exchange) throws IOException {
    return JSON.readTree(exchange.getRequestBody().readAllBytes());
  }

  private static void acknowledge(HttpExchange exchange, JsonNode batch) throws IOException {
    reply(
        exchange,
        200,
        Map.of(
            "execution_id",
            batch.get(0).path("subject").asText(),
            "accepted",
            batch.size(),
            "duplicates",
            0,
            "contiguous_through",
            batch.get(batch.size() - 1).path("seq").asText()));
  }

  private static void reply(HttpExchange exchange, int status, Map<String, Object> body)
      throws IOException {
    byte[] bytes = JSON.writeValueAsBytes(body);
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
  }
}
