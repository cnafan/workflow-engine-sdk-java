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
package dev.openan.workflow.engine.examples.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.openan.workflow.engine.client.ExtensionSender;
import dev.openan.workflow.engine.client.NotificationSubscription;
import dev.openan.workflow.engine.examples.workbench.WorkbenchAgentCatalog;
import dev.openan.workflow.engine.model.SendMessageResult;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ExtensionPrePositionerTest {
  private static org.a2aproject.sdk.spec.AgentCard city1Card() {
    return new WorkbenchAgentCatalog()
        .load().stream()
            .filter(card -> "SPN Domain Agent City1".equals(card.name()))
            .findFirst()
            .orElseThrow();
  }

  private static org.a2aproject.sdk.spec.AgentCard city2Card() {
    return new WorkbenchAgentCatalog()
        .load().stream()
            .filter(card -> "SPN Domain Agent City2".equals(card.name()))
            .findFirst()
            .orElseThrow();
  }

  private static NotificationSubscription newSubscription(String agentName) throws Exception {
    Constructor<NotificationSubscription> constructor =
        NotificationSubscription.class.getDeclaredConstructor(
            String.class, String.class, Runnable.class);
    constructor.setAccessible(true);
    return constructor.newInstance(agentName, "notification-context", (Runnable) () -> {});
  }

  private static void acknowledge(NotificationSubscription subscription, String state)
      throws Exception {
    Method acknowledge =
        NotificationSubscription.class.getDeclaredMethod("acknowledge", SendMessageResult.class);
    acknowledge.setAccessible(true);
    acknowledge.invoke(
        subscription, SendMessageResult.builder().taskState(state).text("subscribed").build());
  }

  private static ExtensionSender sender(Invocation invocation) {
    return (ExtensionSender)
        Proxy.newProxyInstance(
            ExtensionSender.class.getClassLoader(),
            new Class<?>[] {ExtensionSender.class},
            (proxy, method, args) -> invocation.invoke(method, args));
  }

  @org.junit.jupiter.api.BeforeEach
  void configureOfflineContentSdk() throws Exception {
    dev.openan.workflow.engine.examples.testsupport.OfflineA2ATLlmClient.install();
    System.setProperty(
        "a2at.env.path",
        java.nio.file.Path.of(getClass().getResource("/a2at-e2e.env").toURI()).toString());
  }

  @org.junit.jupiter.api.AfterEach
  void clearOfflineConfiguration() {
    System.clearProperty("a2at.env.path");
  }

  @Test
  void notificationFailureDoesNotBecomeAWorkflowStartupCondition() {    AtomicBoolean authorizationAttempted = new AtomicBoolean();
    ExtensionSender authorizationSender =
        sender(
            (method, args) -> {
              if ("sendAuthorization".equals(method.getName())) {
                authorizationAttempted.set(true);
                return CompletableFuture.completedFuture(
                    SendMessageResult.builder()
                        .taskState("TASK_STATE_COMPLETED")
                        .text("authorized")
                        .build());
              }
              throw new UnsupportedOperationException(method.getName());
            });
    ExtensionSender notificationSender =
        sender(
            (method, args) -> {
              if ("openNotification".equals(method.getName())) {
                throw new IllegalStateException("subscription rejected");
              }
              throw new UnsupportedOperationException(method.getName());
            });

    List<NotificationSubscription> subscriptions =
        new ExtensionPrePositioner()
            .prePosition(
                authorizationSender,
                notificationSender,
                List.of(city1Card()),
                (handle, received) -> {});

    assertTrue(authorizationAttempted.get());
    assertTrue(subscriptions.isEmpty());
  }

  @Test
  void authorizationFailureDoesNotBlockSubscriptionOrWorkflowStartup() throws Exception {
    NotificationSubscription subscription = newSubscription("SPN Domain Agent City1");
    AtomicBoolean notificationAttempted = new AtomicBoolean();
    ExtensionSender authorizationSender =
        sender(
            (method, args) -> {
              if ("sendAuthorization".equals(method.getName())) {
                return CompletableFuture.failedFuture(
                    new IllegalStateException("authorization rejected"));
              }
              throw new UnsupportedOperationException(method.getName());
            });
    ExtensionSender notificationSender =
        sender(
            (method, args) -> {
              if ("openNotification".equals(method.getName())) {
                notificationAttempted.set(true);
                return subscription;
              }
              throw new UnsupportedOperationException(method.getName());
            });
    CountDownLatch registered = new CountDownLatch(1);
    AtomicReference<NotificationSubscription> registeredSubscription = new AtomicReference<>();

    CompletableFuture<List<NotificationSubscription>> result =
        CompletableFuture.supplyAsync(
            () ->
                new ExtensionPrePositioner()
                    .prePosition(
                        authorizationSender,
                        notificationSender,
                        List.of(city1Card()),
                        (handle, received) -> {},
                        opened -> {
                          registeredSubscription.set(opened);
                          registered.countDown();
                        }));

    assertTrue(registered.await(5, TimeUnit.SECONDS));
    assertFalse(result.isDone(), "registration must happen before waiting for the ACK");
    acknowledge(subscription, "TASK_STATE_WORKING");

    assertEquals(List.of(subscription), result.get(5, TimeUnit.SECONDS));
    assertTrue(notificationAttempted.get());
    assertSame(subscription, registeredSubscription.get());
  }

  @Test
  void agentsArePositionedInParallel() throws Exception {
    // Both agents must be inside openNotification concurrently: each call waits on the
    // barrier, so a serial implementation can never satisfy it and fails via the
    // resulting IllegalStateException (counted as a notification failure).
    CountDownLatch bothEntered = new CountDownLatch(2);
    NotificationSubscription city1Subscription = newSubscription("SPN Domain Agent City1");
    NotificationSubscription city2Subscription = newSubscription("SPN Domain Agent City2");
    ExtensionSender authorizationSender =
        sender(
            (method, args) -> {
              if ("sendAuthorization".equals(method.getName())) {
                return CompletableFuture.completedFuture(
                    SendMessageResult.builder()
                        .taskState("TASK_STATE_COMPLETED")
                        .text("authorized")
                        .build());
              }
              throw new UnsupportedOperationException(method.getName());
            });
    ExtensionSender notificationSender =
        sender(
            (method, args) -> {
              if ("openNotification".equals(method.getName())) {
                bothEntered.countDown();
                if (!bothEntered.await(5, TimeUnit.SECONDS)) {
                  throw new IllegalStateException(
                      "agents are not pre-positioned in parallel: only one entered openNotification");
                }
                NotificationSubscription sub =
                    "SPN Domain Agent City1".equals(args[0])
                        ? city1Subscription
                        : city2Subscription;
                acknowledge(sub, "TASK_STATE_WORKING");
                return sub;
              }
              throw new UnsupportedOperationException(method.getName());
            });

    List<NotificationSubscription> subscriptions =
        new ExtensionPrePositioner()
            .prePosition(
                authorizationSender,
                notificationSender,
                List.of(city1Card(), city2Card()),
                (handle, received) -> {});

    assertEquals(2, subscriptions.size());
  }

  @Test
  void workbenchOnlyTargetListsCompleteWithoutAnyProtocolCall() {
    AtomicBoolean attempted = new AtomicBoolean();
    ExtensionSender sender =
        sender(
            (method, args) -> {
              attempted.set(true);
              throw new AssertionError("no extension may be sent to the workbench itself");
            });

    assertEquals(
        List.of(),
        new ExtensionPrePositioner()
            .prePosition(sender, sender, List.of(workbenchCard()), (handle, received) -> {}));
    assertFalse(attempted.get());
  }

  @Test
  void fourArgPrePositionDelegatesWithoutANotificationCallback() throws Exception {
    NotificationSubscription subscription = newSubscription("SPN Domain Agent City1");
    ExtensionSender authorizationSender =
        sender(
            (method, args) -> {
              if ("sendAuthorization".equals(method.getName())) {
                return CompletableFuture.completedFuture(
                    SendMessageResult.builder()
                        .taskState("TASK_STATE_COMPLETED")
                        .text("authorized")
                        .build());
              }
              throw new UnsupportedOperationException(method.getName());
            });
    ExtensionSender notificationSender =
        sender(
            (method, args) -> {
              if ("openNotification".equals(method.getName())) {
                acknowledge(subscription, "TASK_STATE_WORKING");
                return subscription;
              }
              throw new UnsupportedOperationException(method.getName());
            });

    List<NotificationSubscription> subscriptions =
        new ExtensionPrePositioner()
            .prePosition(authorizationSender, notificationSender, List.of(city1Card()));

    assertEquals(List.of(subscription), subscriptions);
  }

  @Test
  void authorizationStateFailuresAreCountedAndDoNotAbortOtherAgents() throws Exception {
    // Authorization answers with a state the protocol never accepts for the ack: the run must be
    // counted as a failure, not thrown at the lifecycle caller.
    ExtensionSender authorizationSender =
        sender(
            (method, args) -> {
              if ("sendAuthorization".equals(method.getName())) {
                return CompletableFuture.completedFuture(
                    SendMessageResult.builder()
                        .taskState("TASK_STATE_INPUT_REQUIRED")
                        .text("unexpected negotiation")
                        .build());
              }
              throw new UnsupportedOperationException(method.getName());
            });
    NotificationSubscription subscription = newSubscription("SPN Domain Agent City1");
    ExtensionSender notificationSender =
        sender(
            (method, args) -> {
              if ("openNotification".equals(method.getName())) {
                acknowledge(subscription, "TASK_STATE_WORKING");
                return subscription;
              }
              throw new UnsupportedOperationException(method.getName());
            });

    List<NotificationSubscription> subscriptions =
        new ExtensionPrePositioner()
            .prePosition(
                authorizationSender, notificationSender, List.of(city1Card()), (h, r) -> {});

    assertEquals(List.of(subscription), subscriptions);
  }

  @Test
  void validatorMismatchRetriesTheAuthorizationSendBeforeCountingAFailure() throws Exception {
    AtomicInteger sends = new AtomicInteger();
    ExtensionSender authorizationSender =
        sender(
            (method, args) -> {
              if ("sendAuthorization".equals(method.getName())) {
                sends.incrementAndGet();
                // The documented validator-mismatch retry marker: same failure every attempt.
                return CompletableFuture.completedFuture(
                    SendMessageResult.builder()
                        .taskState("TASK_STATE_FAILED")
                        .text("Authorization-T validation failed")
                        .build());
              }
              throw new UnsupportedOperationException(method.getName());
            });
    ExtensionSender notificationSender =
        sender(
            (method, args) -> {
              throw new UnsupportedOperationException(method.getName());
            });

    List<NotificationSubscription> subscriptions =
        new ExtensionPrePositioner()
            .prePosition(
                authorizationSender, notificationSender, List.of(city1Card()), (h, r) -> {});

    assertTrue(subscriptions.isEmpty());
    assertTrue(sends.get() >= 2, "the mismatch marker must trigger the retry path");
  }

  private static org.a2aproject.sdk.spec.AgentCard workbenchCard() {
    return new WorkbenchAgentCatalog()
        .load().stream()
            .filter(card -> card.name().contains("Workbench"))
            .findFirst()
            .orElseThrow();
  }

  @FunctionalInterface
  private interface Invocation {
    Object invoke(Method method, Object[] args) throws Throwable;
  }
}
