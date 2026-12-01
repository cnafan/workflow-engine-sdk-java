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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import net.openan.observability.Observability;
import org.junit.jupiter.api.Test;

/**
 * A host that owns the observability API hands it to the runner through this factory, so every
 * workflow execution built from it reports to the same backend.
 */
class WorkflowExecutionFactoryTest {

  /**
   * The builder the factory returns carries exactly the observability the factory was built with.
   */
  @Test
  void builderCarriesTheHostObservability() throws Exception {
    Observability observability = mock(Observability.class);
    var factory = new WorkflowExecutionFactory(observability);

    ExecutePsop.Builder builder = factory.builder();

    assertNotNull(builder);
    var field = ExecutePsop.Builder.class.getDeclaredField("observability");
    field.setAccessible(true);
    assertSame(observability, field.get(builder));
  }

  @Test
  void theFactoryRefusesToBuildWithoutAnObservability() {
    assertThrows(NullPointerException.class, () -> new WorkflowExecutionFactory(null));
  }
}
