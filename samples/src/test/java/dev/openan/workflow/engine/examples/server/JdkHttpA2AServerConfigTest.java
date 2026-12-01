/*
 * Copyright (c) 2026 Huawei Technologies Co., Ltd.
 * All Rights Reserved.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.openan.workflow.engine.examples.server;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.openan.workflow.engine.examples.agents.SpnDomainAgentCity1Executor;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Server construction contracts that need no traffic: the SSE path prefix is derived from the
 * card's interfaces (a non-HTTP+JSON card keeps the root context), an unparseable interface URL is
 * ignored by the prefix probe, and a server that cannot bind its port is torn down cleanly before
 * the bind failure is rethrown.
 */
@Timeout(120)
class JdkHttpA2AServerConfigTest {

  /** A structurally valid card whose interfaces are replaced by the caller. */
  private static Map<String, Object> card(List<Map<String, Object>> interfaces) {
    return new java.util.LinkedHashMap<>(
        Map.of(
            "name",
            "path-prefix-agent",
            "description",
            "test",
            "provider",
            Map.of("organization", "test", "url", ""),
            "version",
            "1.0.0",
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
            "defaultInputModes",
            List.of("text/plain"),
            "defaultOutputModes",
            List.of("text/plain"),
            "skills",
            List.of(Map.of("id", "t", "name", "t", "description", "t", "tags", List.of())),
            "supportedInterfaces",
            interfaces));
  }

  private static void shutdown(JdkHttpA2AServer server) {
    try {
      server.close();
    } catch (RuntimeException ignored) {
      // best-effort teardown, mirroring OmcAgentLauncher
    }
  }

  // TC-ENG | aCardWithoutAnHttpJsonInterfaceKeepsTheRootContext
  //
  // 输入: 卡片只有 GRPC 绑定的接口
  // 预期输出: 前缀探测循环走完（无 HTTP+JSON 命中），服务器照常构建
  // 断言点: 构造 + close 不抛出
  // 防回归: 非HTTP+JSON 卡片导致服务器构建崩溃即失败
  @Test
  void aCardWithoutAnHttpJsonInterfaceKeepsTheRootContext() throws Exception {
    JdkHttpA2AServer server =
        new JdkHttpA2AServer(
            "127.0.0.1",
            0,
            card(List.of(Map.of("protocolBinding", "GRPC", "protocolVersion", "1.0",
                "url", "https://127.0.0.1:1", "tenant", ""))),
            new SpnDomainAgentCity1Executor());
    shutdown(server);
    assertTrue(server.getAgentCard().containsKey("name"));
  }

  // TC-ENG | anUnparseableInterfaceUrlIsIgnoredByThePrefixProbe
  //
  // 输入: HTTP+JSON 接口的 URL 无法被 URI.create 解析
  // 预期输出: 前缀探测忽略该异常，服务器照常构建
  // 断言点: 构造 + close 不抛出
  // 防回归: 坏 URL 让前缀探测抛出即失败
  @Test
  void anUnparseableInterfaceUrlIsIgnoredByThePrefixProbe() throws Exception {
    JdkHttpA2AServer server =
        new JdkHttpA2AServer(
            "127.0.0.1",
            0,
            card(
                List.of(
                    Map.of(
                        "protocolBinding",
                        "HTTP+JSON",
                        "protocolVersion",
                        "1.0",
                        "url",
                        "http://[bad-uri",
                        "tenant",
                        ""))),
            new SpnDomainAgentCity1Executor());
    shutdown(server);
    assertTrue(server.getAgentCard().containsKey("name"));
  }

  // TC-ENG | aSecondServerOnABoundPortFailsFastAtConstruction
  //
  // 输入: 两个服务器绑定同一端口
  // 预期输出: 第二个在构造（HttpsServer.create）阶段即抛 BindException，不留活服务器
  // 断言点: IOException/BindException
  // 防回归: 端口冲突被延迟到 start() 才暴露即失败
  @Test
  void aSecondServerOnABoundPortFailsFastAtConstruction() throws Exception {
    int port;
    try (ServerSocket probe = new ServerSocket(0)) {
      port = probe.getLocalPort();
    }
    JdkHttpA2AServer first =
        new JdkHttpA2AServer(
            "127.0.0.1",
            port,
            card(
                List.of(
                    Map.of(
                        "protocolBinding",
                        "HTTP+JSON",
                        "protocolVersion",
                        "1.0",
                        "url",
                        "https://127.0.0.1:" + port + "/a2a",
                        "tenant",
                        ""))),
            new SpnDomainAgentCity1Executor());
    first.start();
    try {
      assertThrows(
          java.io.IOException.class,
          () ->
              new JdkHttpA2AServer(
                  "127.0.0.1",
                  port,
                  card(
                      List.of(
                          Map.of(
                              "protocolBinding",
                              "HTTP+JSON",
                              "protocolVersion",
                              "1.0",
                              "url",
                              "https://127.0.0.1:" + port + "/a2a",
                              "tenant",
                              ""))),
                  new SpnDomainAgentCity1Executor()),
          "a bound port cannot host two servers");
    } finally {
      shutdown(first);
    }
  }

  // TC-ENG | aSecondStartIsRejectedBecauseTheEventBusThreadCannotRestart
  //
  // 输入: 已启动的服务器再次 start()
  // 预期输出: IllegalThreadStateException（事件总线线程不可重启），不留第二个活动状态
  // 断言点: 异常类型；close 后无残留
  // 防回归: 重复启动静默忽略导致状态错乱即失败
  @Test
  void aSecondStartIsRejectedBecauseTheEventBusThreadCannotRestart() throws Exception {
    int port;
    try (ServerSocket probe = new ServerSocket(0)) {
      port = probe.getLocalPort();
    }
    JdkHttpA2AServer server =
        new JdkHttpA2AServer(
            "127.0.0.1",
            port,
            card(
                List.of(
                    Map.of(
                        "protocolBinding",
                        "HTTP+JSON",
                        "protocolVersion",
                        "1.0",
                        "url",
                        "https://127.0.0.1:" + port + "/a2a",
                        "tenant",
                        ""))),
            new SpnDomainAgentCity1Executor());
    server.start();
    try {
      assertThrows(
          IllegalThreadStateException.class, server::start, "a server cannot start twice");
    } finally {
      shutdown(server);
    }
  }
}
