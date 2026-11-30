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

import static org.junit.jupiter.api.Assertions.*;

import dev.openan.workflow.engine.client.WorkflowEngineClient;
import dev.openan.workflow.engine.control.EventCallback;
import dev.openan.workflow.engine.control.NegotiationStrategy;
import dev.openan.workflow.engine.model.*;
import dev.openan.workflow.engine.model.TaskRequest;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.Test;

class HostQuickStartTest {
  @Test
  void publishedHostExampleReachesLocalAggregation() throws Exception {
    var sent = new AtomicInteger();
    var client =
        (WorkflowEngineClient)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {WorkflowEngineClient.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("callbackTimeoutSeconds")) return 10L;
                  // A Proxy forwards interface default methods to this handler instead of running
                  // sendWorkflowTask's default, which would delegate to sendTask on a real client.
                  if (method.getName().equals("sendWorkflowTask")
                      && args != null
                      && args.length == 4) {
                    return ((WorkflowEngineClient) proxy)
                        .sendTask(
                            ((TaskRequest) args[0]).getAgentName(),
                            (MessageContent) args[1],
                            (NegotiationStrategy) args[2],
                            (EventCallback) args[3]);
                  }
                  if (method.getName().equals("sendTask")
                      && (method.getParameterCount() == 3 || method.getParameterCount() == 4)) {
                    sent.incrementAndGet();
                    return CompletableFuture.completedFuture(
                        SendMessageResult.builder()
                            .taskState("TASK_STATE_COMPLETED")
                            .receivedMessages(
                                List.of(
                                    new ReceivedMessage(
                                        MessageContent.text("diagnosis"), Map.of(), List.of())))
                            .build());
                  }
                  return null;
                });
    var result = HostQuickStart.execute(HostQuickStart.workflow("test-agent"), List.of(), client);
    assertTrue(result.isSuccess(), result.getError());
    assertEquals(1, sent.get());
    assertTrue(result.getStepOutputs().get("aggregate").toString().contains("diagnosis"));
  }

  @Test
  void mainRejectsArgumentListsThatAreNotRegistryAgentAndCredentials() {
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class, () -> HostQuickStart.main(new String[] {"only-one"}));
    assertEquals("Expected: registry-url agent-name credentials-json", error.getMessage());
    assertThrows(IllegalArgumentException.class, () -> HostQuickStart.main(new String[0]));
  }

  @Test
  void loadCardsConvertsRegistryJsonMapsIntoTypedAgentCards() throws Exception {
    Map<String, Object> card =
        Map.of(
            "name", "Registry Agent",
            "description", "test",
            "provider", Map.of("organization", "test", "url", ""),
            "version", "1.0.0",
            "capabilities",
                Map.of(
                    "streaming",
                    true,
                    "pushNotifications",
                    false,
                    "extendedAgentCard",
                    false,
                    "extensions",
                    List.of()),
            "defaultInputModes", List.of("text/plain"),
            "defaultOutputModes", List.of("text/plain"),
            "skills",
                List.of(
                    Map.of("id", "test", "name", "test", "description", "test", "tags", List.of())),
            "supportedInterfaces",
                List.of(
                    Map.of(
                        "protocolBinding",
                        "HTTP+JSON",
                        "protocolVersion",
                        "1.0",
                        "url",
                        "https://127.0.0.1:29999",
                        "tenant",
                        "")));
    String payload =
        new com.fasterxml.jackson.databind.ObjectMapper()
            .writeValueAsString(Map.of("agentCards", List.of(card)));
    com.sun.net.httpserver.HttpServer registry =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    registry.createContext(
        "/rest/v1/registry-center/agent-cards",
        exchange -> {
          byte[] bytes = payload.getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          try (var out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    registry.start();
    try {
      var registryClient =
          new dev.openan.workflow.engine.registry.RegistryClient(
              "http://127.0.0.1:" + registry.getAddress().getPort(),
              dev.openan.workflow.engine.registry.HttpAuthProvider.bearer(() -> "test-token"));

      List<AgentCard> cards = HostQuickStart.loadCards(registryClient);

      assertEquals(1, cards.size());
      assertEquals("Registry Agent", cards.get(0).name());
      assertEquals("HTTP+JSON", cards.get(0).supportedInterfaces().get(0).protocolBinding());
    } finally {
      registry.stop(0);
    }
  }
}
