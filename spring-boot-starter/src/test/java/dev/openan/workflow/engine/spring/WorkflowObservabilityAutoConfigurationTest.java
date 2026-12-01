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

package dev.openan.workflow.engine.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.openan.workflow.engine.runner.WorkflowExecutionFactory;
import net.openan.observability.Observability;
import net.openan.observability.ObservabilitySdk;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The workflow observability autoconfiguration wires one host-owned SDK into the runner factory. A
 * host that already started an ObservabilitySdk keeps ownership: the starter reuses it instead of
 * starting a second one, and every bean is skipped unless {@code a2at.observability.enabled} is
 * explicitly true.
 */
class WorkflowObservabilityAutoConfigurationTest {

  @Test
  void observabilityPropertiesDefaultToDisabledAndTheEngineServiceName() {
    WorkflowObservabilityProperties properties = new WorkflowObservabilityProperties();
    assertFalse(properties.isEnabled());
    assertEquals("workflow-engine", properties.getServiceName());
  }

  @Test
  void observabilityPropertiesAcceptAServiceNameAndRejectABlankOne() {
    WorkflowObservabilityProperties properties = new WorkflowObservabilityProperties();
    properties.setEnabled(true);
    assertTrue(properties.isEnabled());
    properties.setServiceName("partner-service");
    assertEquals("partner-service", properties.getServiceName());
    assertThrows(
        IllegalArgumentException.class,
        () -> properties.setServiceName("   "),
        "a blank service name would mislabel every exported signal");
    assertThrows(IllegalArgumentException.class, () -> properties.setServiceName(null));
  }

  @Test
  void whenObservabilityIsDisabledThenNoBeansAreCreated() {
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(WorkflowObservabilityAutoConfiguration.class))
        .run(
            context -> {
              assertFalse(context.containsBean("observabilitySdk"));
              assertFalse(context.containsBean("observability"));
              assertFalse(context.containsBean("workflowExecutionFactory"));
            });
  }

  @Test
  void aHostOwnedSdkIsReusedAndFeedsTheExecutionFactory() {
    ObservabilitySdk sdk = mock(ObservabilitySdk.class);
    Observability observe = mock(Observability.class);
    when(sdk.observe()).thenReturn(observe);

    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(WorkflowObservabilityAutoConfiguration.class))
        .withBean(ObservabilitySdk.class, () -> sdk)
        .withPropertyValues("a2at.observability.enabled=true")
        .run(
            context -> {
              assertSame(sdk, context.getBean(ObservabilitySdk.class));
              assertSame(observe, context.getBean(Observability.class));
              WorkflowExecutionFactory factory = context.getBean(WorkflowExecutionFactory.class);
              assertNotNull(factory);
            });
  }
}
