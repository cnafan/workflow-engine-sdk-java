/*
 * Copyright (c) 2026 Huawei Technologies Co., Ltd.
 * All Rights Reserved.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.openan.workflow.engine.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The durable queue belongs to exactly one host process at a time.
 *
 * <p>These tests pin the boundary a second process meets: an owned namespace is refused (never
 * shared), the pending quota refuses oversized events instead of writing them, and the receipt set
 * stays bounded however many runs are refused.
 */
class EventSpoolOwnershipTest {
  private static final String ENDPOINT = "http://127.0.0.1:1/api/v1/execution-events";
  private static final String SOURCE = "urn:openan:host:ownership-test";

  // TC-ENG | aSecondProcessCannotTakeOverAnOwnedSpoolNamespace
  //
  // 输入: 一个独立的 JVM 子进程先持有 owner.lock，再在本进程打开同一 namespace 的 spool
  // 预期输出: tryLock 得到 null → IOException("Execution spool namespace is already owned")，
  //          原有 pending 事件不被本进程触碰
  // 断言点: 异常类型与消息；跨进程互斥
  // 防回归: 跨进程互斥被弱化为共享即失败
  @Test
  void aSecondProcessCannotTakeOverAnOwnedSpoolNamespace(@TempDir Path root) throws Exception {
    String namespace = EventSpool.namespace(java.net.URI.create(ENDPOINT), SOURCE);
    Path lockFile = root.resolve("reporter-v1").resolve(namespace).resolve("owner.lock");
    Files.createDirectories(lockFile.getParent());

    Path javaHome = Path.of(System.getProperty("java.home"));
    // The launcher name is platform specific: java.exe only exists on Windows.
    String launcher =
        System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java";
    Path java = javaHome.resolve("bin").resolve(launcher);
    Process holder =
        new ProcessBuilder(
                java.toString(),
                "-cp",
                System.getProperty("java.class.path"),
                SpoolLockHolder.class.getName(),
                lockFile.toString())
            .redirectErrorStream(true)
            .start();
    try {
      // Wait until the child actually holds the lock, so the assertion below tests contention.
      String line = readLine(holder.inputReader());
      assertEquals(SpoolLockHolder.HOLDING_MARKER, line, "the holder process must own the lock");

      var owned =
          assertThrows(
              IOException.class,
              () -> new EventSpool(root, namespace, 256L * 1024 * 1024),
              "an owned namespace must not be opened by a second process");
      assertEquals("Execution spool namespace is already owned", owned.getMessage());
    } finally {
      holder.destroy();
      holder.waitFor(10, TimeUnit.SECONDS);
    }
  }

  // TC-ENG | aPendingEventOverTheQuotaIsRefusedNotWritten
  //
  // 输入: maxBytes=100 的 spool，persist 一个 200 字节的非生命周期事件（配额上限 = 90%）
  // 预期输出: IOException("Execution observation spool quota exceeded")，磁盘上没有该事件
  // 断言点: 异常消息 + pending 目录为空
  // 防回归: 超配额写入被静默放行即失败
  @Test
  void aPendingEventOverTheQuotaIsRefusedNotWritten(@TempDir Path root) throws Exception {
    try (EventSpool spool =
        new EventSpool(root, EventSpool.namespace(java.net.URI.create(ENDPOINT), SOURCE), 100)) {
      byte[] oversized = new byte[200]; // 200 bytes against a 90-byte non-lifecycle ceiling
      Path execution = spool.executionFolder(UUID.randomUUID().toString());
      Path event = execution.resolve(EventSpool.eventFileName(1));
      var refused =
          assertThrows(
              IOException.class,
              () ->
                  spool.persistUnlessRejected(
                      event, execution.getFileName().toString(), oversized, false));
      assertEquals("Execution observation spool quota exceeded", refused.getMessage());
      assertTrue(spool.isEmpty(), "a refused event never occupies the quota");
      assertTrue(
          Files.notExists(event), "the oversized event was not written to the pending queue");
    }
  }

  // TC-ENG | rejectedReceiptsAreTrimmedToABoundedSet
  //
  // 输入: rejected 目录已有 2048 份回执，再 reject 一个新执行
  // 预期输出: 最旧的回执被删除，回执总数不超过 2048
  // 断言点: 回执目录的文件数量
  // 防回归: 回执无限增长即失败
  @Test
  void rejectedReceiptsAreTrimmedToABoundedSet(@TempDir Path root) throws Exception {
    try (EventSpool spool =
        new EventSpool(
            root,
            EventSpool.namespace(java.net.URI.create(ENDPOINT), SOURCE),
            256L * 1024 * 1024)) {
      Path rejected =
          root.resolve("reporter-v1")
              .resolve(EventSpool.namespace(java.net.URI.create(ENDPOINT), SOURCE))
              .resolve("rejected");
      Files.createDirectories(rejected);
      for (int i = 0; i < 2048; i++) {
        // Receipt names follow <executionId>.json; only the count matters for the trim bound.
        Files.writeString(rejected.resolve(UUID.randomUUID() + ".json"), "{}");
      }
      Path execution = spool.executionFolder(UUID.randomUUID().toString());
      Files.createDirectories(execution);
      Files.writeString(execution.resolve(EventSpool.eventFileName(1)), "{\"seq\":\"1\"}");
      spool.reject(execution, "{\"status\":409,\"code\":\"EXECUTION_CLOSED\"}");

      try (Stream<Path> receipts = Files.list(rejected)) {
        assertEquals(
            2048,
            receipts.filter(path -> path.toString().endsWith(".json")).count(),
            "receipts stay bounded: the oldest is trimmed for every new refusal");
      }
    }
  }

  private static String readLine(java.io.BufferedReader reader) throws IOException {
    String line = reader.readLine();
    if (line == null) {
      throw new IOException("the lock holder process produced no marker line");
    }
    return line;
  }

  /** A separate JVM that holds the spool's owner.lock until it is destroyed. */
  public static final class SpoolLockHolder {
    static final String HOLDING_MARKER = "holding";

    public static void main(String[] args) throws Exception {
      java.nio.channels.FileChannel channel =
          java.nio.channels.FileChannel.open(
              Path.of(args[0]),
              java.nio.file.StandardOpenOption.CREATE,
              java.nio.file.StandardOpenOption.WRITE);
      java.nio.channels.FileLock lock = channel.tryLock();
      if (lock == null) {
        System.out.println("unavailable");
        return;
      }
      System.out.println(HOLDING_MARKER);
      System.out.flush();
      // Hold until destroyed; a bounded lifetime keeps a crashed test from leaking a process.
      Thread.sleep(TimeUnit.MINUTES.toMillis(5));
      lock.release();
      channel.close();
    }
  }
}
