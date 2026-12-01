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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A2A-T .env resolution contract: an explicitly configured path must exist (fail fast otherwise),
 * and when neither the system property nor A2AT_ENV_PATH can resolve a file the walk up from the
 * working directory ends with null instead of a guess.
 */
class EnvResolverTest {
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
  }

  @Test
  void configuredSystemPropertyResolvesToTheAbsoluteNormalizedPath() throws Exception {
    Path env = tempDir.resolve("demo.env");
    Files.write(env, List.of("A2AT_LANGUAGE=zh-CN"), java.nio.charset.StandardCharsets.UTF_8);
    System.setProperty("a2at.env.path", env.toString());

    String resolved = EnvResolver.resolveEnvPath();

    assertEquals(env.toRealPath().toString(), Path.of(resolved).toRealPath().toString());
  }

  @Test
  void configuredPathThatDoesNotExistFailsFastWithThePathInTheError() {
    Path missing = tempDir.resolve("missing.env");
    System.setProperty("a2at.env.path", missing.toString());

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, EnvResolver::resolveEnvPath);

    assertTrue(error.getMessage().contains(missing.normalize().toString()));
  }

  @Test
  void resolutionWithoutAnyEnvFileReturnsNull() {
    System.clearProperty("a2at.env.path");
    // Walk the user.dir chain from a directory that has no .env anywhere up its ancestors.
    System.setProperty("user.dir", "E:\\OpenAN");

    assertNull(EnvResolver.resolveEnvPath());
  }
}
