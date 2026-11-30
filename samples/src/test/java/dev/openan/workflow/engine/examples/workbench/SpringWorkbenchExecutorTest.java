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

import static dev.openan.workflow.engine.examples.testsupport.ExecutorTestHarness.emitter;
import static dev.openan.workflow.engine.examples.testsupport.ExecutorTestHarness.contextBuilder;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.openan.workflow.engine.examples.config.WorkbenchClientProperties;
import dev.openan.workflow.engine.examples.testsupport.ExecutorTestHarness.RecordingEventQueue;
import dev.openan.workflow.engine.registry.HttpAuthProvider;
import dev.openan.workflow.engine.registry.TlsPolicy;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;
import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Spring executor behavior reachable without the Spring runtime: execution reporting flush fails
 * fast when the center never enabled reporting, and cancellation of an unknown task still notifies
 * the transport. The full execute() pipeline is covered by the E2E tests.
 */
class SpringWorkbenchExecutorTest {

  private static <T> ObjectProvider<T> provider(T value) {
    return new ObjectProvider<>() {
      @Override
      public T getObject() {
        return value;
      }

      @Override
      public T getObject(Object... args) {
        return value;
      }

      @Override
      public T getIfAvailable() {
        return value;
      }

      @Override
      public T getIfUnique() {
        return value;
      }

      @Override
      public T getIfAvailable(Supplier<T> fallback) {
        return value;
      }
    };
  }

  private static SpringWorkbenchExecutor executor() {
    WorkbenchClientProperties properties = new WorkbenchClientProperties();
    properties.setOrchUrl("http://127.0.0.1:1");
    properties.setLocalWorkflowEnabled(false);
    properties.setA2atEnvPath(OfflineEnvForExecutor.envPath());
    AgentCard card = new WorkbenchAgentCatalog().load().get(0);
    HttpAuthProvider auth = uri -> Map.of("Authorization", "Bearer test");
    return new SpringWorkbenchExecutor(
        properties, card, provider(auth), provider(TlsPolicy.strict()));
  }

  /** Loads the test env path lazily; kept in one place for both construction and cleanup. */
  private static final class OfflineEnvForExecutor {
    static String envPath() {
      try {
        return dev.openan.workflow.engine.examples.testsupport.OfflineA2ATLlmClient.envPath();
      } catch (Exception e) {
        throw new IllegalStateException("missing offline test env", e);
      }
    }
  }

  @Test
  void flushExecutionReportingFailsFastWhenTheCenterNeverEnabledReporting() {
    SpringWorkbenchExecutor executor = executor();

    IllegalStateException error =
        assertThrows(
            IllegalStateException.class,
            () -> executor.flushExecutionReporting("exec-1", Duration.ofMillis(100)));

    assertTrue(error.getMessage().contains("did not enable reporting"));
  }

  @Test
  void cancelingAnUnknownTaskStillNotifiesTheTransport() throws Exception {
    SpringWorkbenchExecutor executor = executor();
    RecordingEventQueue queue = new RecordingEventQueue();
    var context = contextBuilder("task-not-running", "ctx-not-running").build();

    executor.cancel(context, emitter(context, queue));

    assertTrue(
        queue.events().stream()
            .anyMatch(
                event ->
                    event instanceof org.a2aproject.sdk.spec.TaskStatusUpdateEvent status
                        && status.status().state()
                            == org.a2aproject.sdk.spec.TaskState.TASK_STATE_CANCELED),
        "the transport must observe the cancellation: " + queue.events());
  }
}
