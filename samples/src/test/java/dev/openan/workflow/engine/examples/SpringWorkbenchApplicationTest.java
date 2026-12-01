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
package dev.openan.workflow.engine.examples;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Bootstrap behavior of the Spring Workbench entry point that is reachable without starting the
 * server itself: loadDotEnv copies the resolved A2A-T .env into system properties and is a no-op
 * when no .env can be resolved. main() itself starts a real Spring Boot service and is exercised by
 * the demo/E2E runs instead.
 */
class SpringWorkbenchApplicationTest {
  private static final String MARKER_KEY = "A2AT_TEST_BOOTSTRAP_MARKER";

  @TempDir Path tempDir;
  private String previousEnvPath;
  private String previousUserDir;

  @BeforeEach
  void rememberSystemState() {
    previousEnvPath = System.getProperty("a2at.env.path");
    previousUserDir = System.getProperty("user.dir");
  }

  @AfterEach
  void restoreSystemState() {
    if (previousEnvPath == null) System.clearProperty("a2at.env.path");
    else System.setProperty("a2at.env.path", previousEnvPath);
    System.setProperty("user.dir", previousUserDir);
    System.clearProperty(MARKER_KEY);
  }

  @Test
  void loadDotEnvCopiesResolvedEnvFileIntoSystemProperties() throws Exception {
    Path env = tempDir.resolve("bootstrap.env");
    Files.write(env, List.of(MARKER_KEY + "=loaded-42"), java.nio.charset.StandardCharsets.UTF_8);
    System.setProperty("a2at.env.path", env.toString());

    SpringWorkbenchApplication.loadDotEnv();

    assertEquals("loaded-42", System.getProperty(MARKER_KEY));
  }

  @Test
  void loadDotEnvWithoutResolvableEnvFileLeavesPropertiesUntouched() {
    System.clearProperty("a2at.env.path");
    // Walk the user.dir chain from a directory that has no .env anywhere up its ancestors.
    System.setProperty("user.dir", "E:\\OpenAN");

    SpringWorkbenchApplication.loadDotEnv();

    assertNull(System.getProperty(MARKER_KEY), "no env file may be loaded when resolution returns null");
  }
}
