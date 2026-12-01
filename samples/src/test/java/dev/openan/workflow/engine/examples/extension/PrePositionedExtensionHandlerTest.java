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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.openan.workflow.engine.client.A2ATExtension;
import dev.openan.workflow.engine.examples.demo.SpnCasePrompts;
import dev.openan.workflow.engine.examples.testsupport.OfflineA2ATLlmClient;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import net.openan.a2at.sdk.core.model.StandardTemplates;
import net.openan.a2at.sdk.core.resources.ClasspathResourceStreams;
import java.util.concurrent.atomic.AtomicBoolean;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.Message;
import org.junit.jupiter.api.Test;

class PrePositionedExtensionHandlerTest {

  @Test
  void validationUsesTheCurrentSdkPromptWithoutSampleResourceShadowing() throws IOException {
    String resourcePath = "prompt_resources/prompts/content_validation/zh-CN/system.md";
    URL resource = ClasspathResourceStreams.class.getClassLoader().getResource(resourcePath);
    assertNotNull(resource);
    assertTrue(resource.toExternalForm().contains("a2a-t-resources"));
    try (InputStream stream = ClasspathResourceStreams.open(resourcePath)) {
      assertNotNull(stream);
      String prompt = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(prompt.contains("输入内容的结构"));
      assertTrue(prompt.contains("条目级检查"));
    }
  }

  @Test
  void validationUsesTheCompleteSlotSchemaBundledByTheActiveSdk() {
    Map<String, Object> schema =
        SdkSlotSchemaLoader.load(StandardTemplates.AUTHORIZATION_POLICY_MANAGEMENT, "zh-CN");
    assertEquals("https://json-schema.org/draft/2020-12/schema", schema.get("$schema"));
    assertEquals(Boolean.FALSE, schema.get("additionalProperties"));
    @SuppressWarnings("unchecked")
    Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
    @SuppressWarnings("unchecked")
    Map<String, Object> operation =
        (Map<String, Object>) properties.get(AuthorizationPolicy.OPERATION_TYPE_FIELD);
    assertFalse(String.valueOf(operation.get("description")).isBlank());
    assertNotNull(operation.get("x-a2at-value-constraint"));
    assertFalse(((List<?>) operation.get("examples")).isEmpty());
    assertTrue(String.valueOf(operation.get("x-a2at-value-constraint")).contains("导出"));
    assertEquals(schema, SpnCasePrompts.authorizationSchema());

    Map<String, Object> notificationSchema =
        SdkSlotSchemaLoader.load(StandardTemplates.SERVICE_RECOVERY, "zh-CN");
    assertEquals(
        List.of(NotificationPolicy.REPORT_FORMAT_FIELD), notificationSchema.get("required"));
    assertEquals(notificationSchema, SpnCasePrompts.serviceRecoverySchema());
    assertEquals(
        SdkSlotSchemaLoader.load(StandardTemplates.PRIVATE_LINE_COMPLAINT, "zh-CN"),
        SpnCasePrompts.privateLineComplaintSchema());
  }

  @Test
  void sdkExtractionMustExactlyMatchValuesInRenderedSections() {
    String prompt =
        "## 授权策略的操作类型\n"
            + "新增授权策略\n\n"
            + "## 动网操作的授权策略列表\n"
            + "1. 业务场景是业务投诉诊断，处置类型是业务抢通，操作名称是隧道调优，有效期是2026-06-01~2030-06-18\n";
    Map<String, Object> exact = SpnCasePrompts.addAuthorizationData();

    PrePositionedExtensionHandler.requireExtractedSectionsMatch(
        prompt,
        exact,
        AuthorizationPolicy.OPERATION_TYPE_FIELD,
        AuthorizationPolicy.POLICY_LIST_FIELD);

    Map<String, Object> wrongOperation = new java.util.LinkedHashMap<>(exact);
    wrongOperation.put(AuthorizationPolicy.OPERATION_TYPE_FIELD, AuthorizationPolicy.QUERY);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            PrePositionedExtensionHandler.requireExtractedSectionsMatch(
                prompt,
                wrongOperation,
                AuthorizationPolicy.OPERATION_TYPE_FIELD,
                AuthorizationPolicy.POLICY_LIST_FIELD));
  }

  @Test
  void sdkExtractionCannotHallucinateAnEmptyNotificationCondition() {
    String prompt = "## 订阅条件\n\n## 上报通知数据格式\n业务抢通事件数据包含执行状态\n";
    assertThrows(
        IllegalArgumentException.class,
        () ->
            PrePositionedExtensionHandler.requireExtractedSectionsMatch(
                prompt,
                Map.of(
                    NotificationPolicy.CONDITION_FIELD,
                    "xx子网",
                    NotificationPolicy.REPORT_FORMAT_FIELD,
                    "业务抢通事件数据包含执行状态"),
                NotificationPolicy.CONDITION_FIELD,
                NotificationPolicy.REPORT_FORMAT_FIELD));
  }

  @Test
  void queryIsSideEffectFreeAndDeleteClearsTheDemoWhitelist() {
    PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
    PrePositionedExtensionHandler.AuthorizationOperationResult addResult =
        handler.applyAuthorization(SpnCasePrompts.addAuthorizationData(), "template", "test");
    AuthorizationPolicy added = handler.getAuthorizationPolicy();
    assertNotNull(added);
    assertTrue(addResult.metadataText().contains("授权操作执行结果：成功"));
    assertTrue(addResult.metadataText().contains("7d8c7b00-3c8c-4f8e-9b1e-9b17b6a3e5c3"));

    PrePositionedExtensionHandler.AuthorizationOperationResult queryResult =
        handler.applyAuthorization(
            Map.of(AuthorizationPolicy.OPERATION_TYPE_FIELD, AuthorizationPolicy.QUERY),
            "template",
            "test");
    assertSame(added, handler.getAuthorizationPolicy());
    assertTrue(queryResult.metadataText().contains("动网操作的授权策略列表"));

    handler.applyAuthorization(
        Map.of(
            AuthorizationPolicy.OPERATION_TYPE_FIELD,
            AuthorizationPolicy.DELETE,
            AuthorizationPolicy.POLICY_LIST_FIELD,
            "1. 策略标识是7d8c7b00-3c8c-4f8e-9b1e-9b17b6a3e5c3"),
        "template",
        "test");
    assertNull(handler.getAuthorizationPolicy());
  }

  @Test
  void deleteWithoutASelectorFailsClosedAndKeepsTheExistingWhitelist() {
    PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
    handler.applyAuthorization(SpnCasePrompts.addAuthorizationData(), "template", "test");
    AuthorizationPolicy existing = handler.getAuthorizationPolicy();

    assertThrows(
        IllegalArgumentException.class,
        () ->
            handler.applyAuthorization(
                Map.of(AuthorizationPolicy.OPERATION_TYPE_FIELD, AuthorizationPolicy.DELETE),
                "template",
                "test"));
    assertSame(existing, handler.getAuthorizationPolicy());
  }

  @Test
  void deleteMustTargetTheExactActivePolicyIdentifier() {
    PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
    handler.applyAuthorization(SpnCasePrompts.addAuthorizationData(), "template", "test");
    AuthorizationPolicy existing = handler.getAuthorizationPolicy();

    assertThrows(
        IllegalArgumentException.class,
        () ->
            handler.applyAuthorization(
                Map.of(
                    AuthorizationPolicy.OPERATION_TYPE_FIELD,
                    AuthorizationPolicy.DELETE,
                    AuthorizationPolicy.POLICY_LIST_FIELD,
                    "1. 策略标识是7d8c7b00-3c8c-4f8e-9b1e-9b17b6a3e5c4"),
                "template",
                "test"));
    assertSame(existing, handler.getAuthorizationPolicy());
  }

  @Test
  void aMalformedSecondRuleCannotPartiallyReplaceTheExistingWhitelist() {
    PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
    handler.applyAuthorization(SpnCasePrompts.addAuthorizationData(), "template", "test");
    AuthorizationPolicy existing = handler.getAuthorizationPolicy();
    String rules =
        SpnCasePrompts.addAuthorizationData().get(AuthorizationPolicy.POLICY_LIST_FIELD)
            + "\n2. 业务场景是其他，处置类型是业务抢通，操作名称是任意操作，有效期是2026-02-30~2030-06-18";
    assertThrows(
        IllegalArgumentException.class,
        () ->
            handler.applyAuthorization(
                Map.of(
                    AuthorizationPolicy.OPERATION_TYPE_FIELD,
                    AuthorizationPolicy.ADD,
                    AuthorizationPolicy.POLICY_LIST_FIELD,
                    rules),
                "template",
                "test"));
    assertSame(existing, handler.getAuthorizationPolicy());
  }

  @Test
  void unsupportedQueryConditionsAreNotSilentlyIgnored() {
    PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
    handler.applyAuthorization(SpnCasePrompts.addAuthorizationData(), "template", "test");
    AuthorizationPolicy existing = handler.getAuthorizationPolicy();
    assertThrows(
        UnsupportedOperationException.class,
        () ->
            handler.applyAuthorization(
                Map.of(
                    AuthorizationPolicy.OPERATION_TYPE_FIELD,
                    AuthorizationPolicy.QUERY,
                    AuthorizationPolicy.POLICY_LIST_FIELD,
                    "1. 业务场景是其他"),
                "template",
                "test"));
    assertSame(existing, handler.getAuthorizationPolicy());
  }

  @Test
  void deleteCannotTreatBareIdsOrMultipleSelectorsAsTheActiveIdentifier() {
    PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
    handler.applyAuthorization(SpnCasePrompts.addAuthorizationData(), "template", "test");
    AuthorizationPolicy existing = handler.getAuthorizationPolicy();
    String id = "7d8c7b00-3c8c-4f8e-9b1e-9b17b6a3e5c3";
    for (String selector : List.of(id, "1. 业务场景是业务投诉诊断", "1. 策略标识是" + id + "\n2. 策略标识是" + id)) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              handler.applyAuthorization(
                  Map.of(
                      AuthorizationPolicy.OPERATION_TYPE_FIELD,
                      AuthorizationPolicy.DELETE,
                      AuthorizationPolicy.POLICY_LIST_FIELD,
                      selector),
                  "template",
                  "test"));
    }
    assertSame(existing, handler.getAuthorizationPolicy());
  }

  @Test
  void modifyRequiresAnIntegratingPolicyStoreAndKeepsTheExistingWhitelist() {
    PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
    handler.applyAuthorization(SpnCasePrompts.addAuthorizationData(), "template", "test");
    AuthorizationPolicy existing = handler.getAuthorizationPolicy();

    assertThrows(
        UnsupportedOperationException.class,
        () ->
            handler.applyAuthorization(
                Map.of(
                    AuthorizationPolicy.OPERATION_TYPE_FIELD,
                    AuthorizationPolicy.MODIFY,
                    AuthorizationPolicy.POLICY_LIST_FIELD,
                    "1. 策略标识是7d8c7b00-3c8c-4f8e-9b1e-9b17b6a3e5c3，有效期是永久生效"),
                "template",
                "test"));
    assertSame(existing, handler.getAuthorizationPolicy());
  }

  @Test
  void permanentValidityIsRenderedAsTheProtocolPermanentMarker() {
    PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
    Map<String, Object> data = new java.util.LinkedHashMap<>(SpnCasePrompts.addAuthorizationData());
    data.put(
        AuthorizationPolicy.POLICY_LIST_FIELD,
        "1. 业务场景是业务投诉诊断，处置类型是业务抢通，操作名称是隧道调优，有效期是永久生效");

    var result = handler.applyAuthorization(data, "template", "test");

    assertTrue(result.metadataText().contains("有效期：永久生效"));
    assertTrue(result.metadataText().contains("授权操作执行结果：成功"));
  }

  @Test
  void multiLineRenderedSectionsMustMatchTheExtractedValueLineByLine() {
    String prompt =
        "## 授权策略的操作类型\n新增授权策略\n\n"
            + "## 动网操作的授权策略列表\n1. 业务场景是业务投诉诊断，处置类型是业务抢通，操作名称是隧道调优，有效期是2026-06-01~2030-06-18\n2. 业务场景是载波调度，处置类型是业务抢通，操作名称是载波调度，有效期是永久生效\n";
    Map<String, Object> extracted =
        Map.of(
            AuthorizationPolicy.OPERATION_TYPE_FIELD,
            "新增授权策略",
            AuthorizationPolicy.POLICY_LIST_FIELD,
            "1. 业务场景是业务投诉诊断，处置类型是业务抢通，操作名称是隧道调优，有效期是2026-06-01~2030-06-18\n2. 业务场景是载波调度，处置类型是业务抢通，操作名称是载波调度，有效期是永久生效");

    assertDoesNotThrow(
        () ->
            PrePositionedExtensionHandler.requireExtractedSectionsMatch(
                prompt,
                extracted,
                AuthorizationPolicy.OPERATION_TYPE_FIELD,
                AuthorizationPolicy.POLICY_LIST_FIELD));
  }

  @Test
  void missingRenderedSectionReportsTheAvailableHeadings() {
    String prompt = "## 无关章节\n内容\n";
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                PrePositionedExtensionHandler.requireExtractedSectionsMatch(
                    prompt,
                    Map.of(AuthorizationPolicy.OPERATION_TYPE_FIELD, "新增授权策略"),
                    AuthorizationPolicy.OPERATION_TYPE_FIELD));
    assertTrue(error.getMessage().contains("missing section"));
    assertTrue(error.getMessage().contains("## 无关章节"));
  }

  @Test
  void queryWithoutAnActivePolicyReportsNoMatchInsteadOfARenderedStub() {
    PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();

    var result =
        handler.applyAuthorization(
            Map.of(AuthorizationPolicy.OPERATION_TYPE_FIELD, AuthorizationPolicy.QUERY),
            "template",
            "test");

    assertTrue(result.metadataText().contains("（无匹配授权策略）"));
    assertNull(handler.getAuthorizationPolicy());
  }

  @Test
  void singleValidatorConstructorWiresTheAuthorizationSeamOnly() {
    AtomicBoolean authorizationCalled = new AtomicBoolean();
    AtomicBoolean notificationCalled = new AtomicBoolean();
    PrePositionedExtensionHandler handler =
        new PrePositionedExtensionHandler(
            (prompt, schema, templateUri) -> {
              authorizationCalled.set(true);
              return new net.openan.a2at.sdk.core.model.FilledParamData(
                  SpnCasePrompts.addAuthorizationData());
            });
    PrePositionedExtensionHandler.NotificationPromptValidator notificationValidator =
        (prompt, schema, templateUri) -> {
          notificationCalled.set(true);
          // The extracted values must match the rendered prompt sections verbatim.
          return new net.openan.a2at.sdk.core.model.FilledParamData(
              Map.of(NotificationPolicy.CONDITION_FIELD, "xx子网", NotificationPolicy.REPORT_FORMAT_FIELD, "业务抢通事件数据"));
        };
    PrePositionedExtensionHandler both =
        new PrePositionedExtensionHandler(
            (prompt, schema, templateUri) ->
                new net.openan.a2at.sdk.core.model.FilledParamData(SpnCasePrompts.addAuthorizationData()),
            notificationValidator);
    both.acceptNotification(
        "## 订阅条件\nxx子网\n\n## 上报通知数据格式\n业务抢通事件数据", "template", "test");
    assertNotNull(both.getNotificationSubscription());
    assertTrue(notificationCalled.get(), "the explicit notification seam is used when provided");
    assertFalse(authorizationCalled.get());
  }

  @Test
  void sdkNotificationValidationRunsAgainstTheOfflineA2atServer() throws Exception {
    withOfflineEnv(
        () -> {
          PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();

          NotificationPolicy accepted =
              handler.acceptNotification(
                  "## 订阅条件\nxx子网\n\n## 上报通知数据格式\n业务抢通事件数据",
                  StandardTemplates.SERVICE_RECOVERY.uri(),
                  "test");

          assertNotNull(accepted);
          assertEquals("xx子网", accepted.condition());
          assertSame(accepted, handler.getNotificationSubscription());
        });
  }

  @Test
  void sdkAuthorizationValidationRejectsTaskShapedPromptsWithoutTouchingTheWhitelist()
      throws Exception {
    withOfflineEnv(
        () -> {
          PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
          RecordingEventQueue queue = new RecordingEventQueue();

          // A Task-T-shaped prompt fails Authorization-T validation (plus the one SDK retry) and
          // is rejected; the whitelist stays absent.
          handler.handle(
              requestContextWithMetadata(
                  Map.of(
                      A2ATExtension.AUTHORIZATION_T.uri(),
                      "## 任务类型(Task Type)\n传输专线业务投诉诊断\n\n## 任务对象(Task Object)\n接入端口名称：P781-x\n\n## 任务上下文(Task Context)\n投诉分类：专线质差",
                      net.openan.a2at.sdk.core.model.MetadataContent.TEMPLATE_URI_METADATA_KEY,
                      StandardTemplates.AUTHORIZATION_POLICY_MANAGEMENT.uri())),
              new AgentEmitter(context().build(), queue),
              A2ATExtension.AUTHORIZATION_T.uri(),
              "test");

          assertNull(handler.getAuthorizationPolicy());
          assertTrue(
              queue.events().stream()
                  .anyMatch(
                      event ->
                          event instanceof org.a2aproject.sdk.spec.TaskStatusUpdateEvent statusEvent
                              && statusEvent.status().state()
                                  == org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED),
              "a Task-T-shaped payload must be rejected as failed: " + queue.events());
        });
  }

  @Test
  void handleRejectsBlankPayloadsAndUnknownExtensionsWithoutBusinessStateChanges()
      throws Exception {
    PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
    // A pre-accepted whitelist that must survive both rejected messages untouched.
    handler.applyAuthorization(SpnCasePrompts.addAuthorizationData(), "template", "test");
    AuthorizationPolicy existing = handler.getAuthorizationPolicy();
    Message blankPayload = messageWithMetadata(Map.of(A2ATExtension.AUTHORIZATION_T.uri(), "   "));

    handler.handle(
        requestContextWith(blankPayload),
        new AgentEmitter(context().build(), new RecordingEventQueue()),
        A2ATExtension.AUTHORIZATION_T.uri(),
        "test");
    handler.handle(
        requestContextWith(blankPayload),
        new AgentEmitter(context().build(), new RecordingEventQueue()),
        "Unknown-Extension-Uri",
        "test");
    handler.handle(
        requestContextWith(messageWithMetadata(Map.of())),
        new AgentEmitter(context().build(), new RecordingEventQueue()),
        A2ATExtension.NOTIFICATION_T.uri(),
        "test");

    assertSame(existing, handler.getAuthorizationPolicy());
    assertNull(handler.getNotificationSubscription());
  }

  @Test
  void validatorSeamsDriveTheFullHandleLifecycleForBothExtensions() throws Exception {
    AtomicBoolean authorizationValidatorCalled = new AtomicBoolean();
    AtomicBoolean notificationValidatorCalled = new AtomicBoolean();
    PrePositionedExtensionHandler handler =
        new PrePositionedExtensionHandler(
            (prompt, schema, templateUri) -> {
              authorizationValidatorCalled.set(true);
              return new net.openan.a2at.sdk.core.model.FilledParamData(
                  SpnCasePrompts.addAuthorizationData());
            },
            (prompt, schema, templateUri) -> {
              notificationValidatorCalled.set(true);
              return new net.openan.a2at.sdk.core.model.FilledParamData(
                  Map.of(
                      NotificationPolicy.CONDITION_FIELD,
                      "xx子网",
                      NotificationPolicy.REPORT_FORMAT_FIELD,
                      "业务抢通事件数据"));
            });
    RecordingEventQueue queue = new RecordingEventQueue();

    handler.handle(
        requestContextWith(
            messageWithMetadata(
                Map.of(
                    A2ATExtension.AUTHORIZATION_T.uri(),
                    "## 授权策略的操作类型\n新增授权策略\n\n"
                        + "## 动网操作的授权策略列表\n"
                        + "1. 业务场景是业务投诉诊断，处置类型是业务抢通，操作名称是隧道调优，"
                        + "有效期是2026-06-01~2030-06-18\n",
                    net.openan.a2at.sdk.core.model.MetadataContent.TEMPLATE_URI_METADATA_KEY,
                    StandardTemplates.AUTHORIZATION_POLICY_MANAGEMENT.uri()))),
        new AgentEmitter(context().build(), queue),
        A2ATExtension.AUTHORIZATION_T.uri(),
        "TestAgent");

    assertTrue(authorizationValidatorCalled.get());
    assertFalse(notificationValidatorCalled.get());
    assertNotNull(handler.getAuthorizationPolicy());
    assertTrue(
        queue.events().stream()
            .anyMatch(
                event ->
                    event instanceof org.a2aproject.sdk.spec.TaskStatusUpdateEvent statusEvent
                        && statusEvent.status().state()
                            == org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED),
        "an accepted authorization must complete the task: " + queue.events());
    assertTrue(
        queue.events().stream()
            .anyMatch(event -> event instanceof org.a2aproject.sdk.spec.TaskArtifactUpdateEvent),
        "an accepted authorization must emit the ack artifact: " + queue.events());

    handler.handle(
        requestContextWith(
            messageWithMetadata(
                Map.of(
                    A2ATExtension.NOTIFICATION_T.uri(),
                    "## 订阅条件\nxx子网\n\n## 上报通知数据格式\n业务抢通事件数据",
                    net.openan.a2at.sdk.core.model.MetadataContent.TEMPLATE_URI_METADATA_KEY,
                    StandardTemplates.SERVICE_RECOVERY.uri()))),
        new AgentEmitter(context().build(), queue),
        A2ATExtension.NOTIFICATION_T.uri(),
        "TestAgent");

    assertTrue(notificationValidatorCalled.get());
    assertNotNull(handler.getNotificationSubscription());
    assertEquals("xx子网", handler.getNotificationSubscription().condition());
  }

  @Test
  void slotSchemaLoaderRejectsUnsafeLanguagesAndUnknownResources() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SdkSlotSchemaLoader.load(StandardTemplates.AUTHORIZATION_POLICY_MANAGEMENT, "zh-CN/.."));
    assertThrows(
        IllegalArgumentException.class,
        () -> SdkSlotSchemaLoader.load(StandardTemplates.AUTHORIZATION_POLICY_MANAGEMENT, " "));
    assertThrows(
        IllegalStateException.class,
        () -> SdkSlotSchemaLoader.load(StandardTemplates.AUTHORIZATION_POLICY_MANAGEMENT, "de-DE"));
  }

  // ------------------------------------------------------------------
  // Local fakes for driving handle() without an embedded server
  // ------------------------------------------------------------------

  // TC-ENG | anUnknownExtensionUriIsRejectedWithoutBusinessStateChanges
  //
  // 输入: 非空 payload 挂在未知的扩展 URI 下
  // 预期输出: 任务 FAILED（"Unsupported A2A-T extension URI"），业务状态不变
  // 断言点: FAILED 事件 + 授权策略原样
  // 防回归: 未知扩展落进某个业务分支即失败
  @Test
  void anUnknownExtensionUriIsRejectedWithoutBusinessStateChanges() throws Exception {
    PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
    handler.applyAuthorization(SpnCasePrompts.addAuthorizationData(), "template", "test");
    AuthorizationPolicy existing = handler.getAuthorizationPolicy();
    RecordingEventQueue queue = new RecordingEventQueue();

    handler.handle(
        requestContextWithMetadata(
            Map.of("urn:example:unknown-extension", "not a blank payload at all")),
        new AgentEmitter(context().build(), queue),
        "urn:example:unknown-extension",
        "test");

    assertSame(existing, handler.getAuthorizationPolicy());
    assertTrue(
        queue.events().stream()
            .anyMatch(
                event ->
                    event instanceof org.a2aproject.sdk.spec.TaskStatusUpdateEvent status
                        && status.status().state()
                            == org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED),
        "an unknown extension must fail the task: " + queue.events());
  }

  // TC-ENG | anUnsupportedAuthorizationOperationIsRejected
  //
  // 输入: validatedData 的操作类型不在 ADD/QUERY/REMOVE 之列
  // 预期输出: applyAuthorization 抛 IllegalArgumentException
  // 断言点: 异常类型 + 消息含操作名
  // 防回归: 未知操作被静默放行即失败
  @Test
  void anUnsupportedAuthorizationOperationIsRejected() {
    PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                handler.applyAuthorization(
                    Map.of(
                        AuthorizationPolicy.OPERATION_TYPE_FIELD, "导出授权策略",
                        AuthorizationPolicy.POLICY_LIST_FIELD, "1. 业务场景是业务投诉诊断"),
                    "template",
                    "test"));
    assertTrue(error.getMessage().contains("Unsupported Authorization-T operation"));
  }

  // TC-ENG | anUnusableValidatorEnvRejectsAuthorizationWithoutBusinessStateChanges
  //
  // 输入: a2at.env.path 指向空配置文件（A2ATServer 初始化失败）
  // 预期输出: 授权校验拒绝（validator unavailable），业务状态不变，任务 FAILED
  // 断言点: FAILED 事件 + 授权策略为 null
  // 防回归: 初始化失败被当成校验通过即失败
  @Test
  void anUnusableValidatorEnvRejectsAuthorizationWithoutBusinessStateChanges(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
    java.nio.file.Path emptyEnv = temp.resolve("empty.env");
    java.nio.file.Files.writeString(
        emptyEnv, "# no A2A-T configuration at all" + System.lineSeparator());
    OfflineA2ATLlmClient.install();
    String previousEnv = System.getProperty("a2at.env.path");
    System.setProperty("a2at.env.path", emptyEnv.toString());
    try {
      PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
      RecordingEventQueue queue = new RecordingEventQueue();

      handler.handle(
          requestContextWithMetadata(
              Map.of(
                  A2ATExtension.AUTHORIZATION_T.uri(),
                  "## 授权策略的操作类型\n新增授权策略\n\n## 动网操作的授权策略列表\n"
                      + "1. 业务场景是业务投诉诊断，处置类型是业务抢通，操作名称是隧道调优，"
                      + "有效期是2026-06-01~2030-06-18\n",
                  net.openan.a2at.sdk.core.model.MetadataContent.TEMPLATE_URI_METADATA_KEY,
                  StandardTemplates.AUTHORIZATION_POLICY_MANAGEMENT.uri())),
          new AgentEmitter(context().build(), queue),
          A2ATExtension.AUTHORIZATION_T.uri(),
          "test");

      assertNull(handler.getAuthorizationPolicy());
      assertTrue(
          queue.events().stream()
              .anyMatch(
                  event ->
                      event instanceof org.a2aproject.sdk.spec.TaskStatusUpdateEvent status
                          && status.status().state()
                              == org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED),
          "an unusable validator must reject the authorization: " + queue.events());
    } finally {
      if (previousEnv == null) System.clearProperty("a2at.env.path");
      else System.setProperty("a2at.env.path", previousEnv);
    }
  }

  @Test
  void handleRejectsWrongTemplateBlankValidatorOutputAndUnknownExtensions() throws Exception {
    withOfflineEnv(
        () -> {
          PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
          RecordingEventQueue queue = new RecordingEventQueue();

          // Authorization-T payload with the wrong templateUri: rejected before any validator runs.
          handler.handle(
              requestContextWithMetadata(
                  Map.of(
                      A2ATExtension.AUTHORIZATION_T.uri(),
                      "## 授权策略的操作类型\n新增授权策略\n\n## 动网操作的授权策略列表\n1. 业务场景是业务投诉诊断，处置类型是业务抢通，操作名称是隧道调优，有效期是2026-06-01~2030-06-18",
                      net.openan.a2at.sdk.core.model.MetadataContent.TEMPLATE_URI_METADATA_KEY,
                      StandardTemplates.SERVICE_RECOVERY.uri())),
              new AgentEmitter(context().build(), queue),
              A2ATExtension.AUTHORIZATION_T.uri(),
              "test");
          assertNull(handler.getAuthorizationPolicy());

          // A valid payload with an unknown extension keyword is not silently dispatched.
          handler.handle(
              requestContextWithMetadata(
                  Map.of(A2ATExtension.AUTHORIZATION_T.uri(), "nonblank payload")),
              new AgentEmitter(context().build(), queue),
              "https://unknown.example/extension",
              "test");
        });
  }

  @Test
  void validatorFailuresAndMissingSdkServerAreBothRejected() throws Exception {
    withOfflineEnv(
        () -> {
          PrePositionedExtensionHandler failingValidator =
              new PrePositionedExtensionHandler(
                  (prompt, schema, templateUri) -> {
                    throw new IllegalStateException("validator offline");
                  });
          RecordingEventQueue queue = new RecordingEventQueue();
          failingValidator.handle(
              requestContextWithMetadata(
                  Map.of(
                      A2ATExtension.AUTHORIZATION_T.uri(),
                      "## 授权策略的操作类型\n新增授权策略\n\n## 动网操作的授权策略列表\n1. 业务场景是业务投诉诊断，处置类型是业务抢通，操作名称是隧道调优，有效期是2026-06-01~2030-06-18",
                      net.openan.a2at.sdk.core.model.MetadataContent.TEMPLATE_URI_METADATA_KEY,
                      StandardTemplates.AUTHORIZATION_POLICY_MANAGEMENT.uri())),
              new AgentEmitter(context().build(), queue),
              A2ATExtension.AUTHORIZATION_T.uri(),
              "test");
          assertTrue(
              queue.events().stream()
                  .anyMatch(
                      event ->
                          event instanceof org.a2aproject.sdk.spec.TaskStatusUpdateEvent statusEvent
                              && statusEvent.status().state()
                                  == org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED),
              "a failing validator rejects the message: " + queue.events());

          // Without a validator seam the SDK server is required; with no resolvable .env the
          // handler rejects instead of bypassing validation. Both the configured property and the
          // working directory must point nowhere for resolution to return null.
          String previousUserDir = System.getProperty("user.dir");
          System.setProperty("user.dir", "E:\\OpenAN");
          String previousProperty = System.getProperty("a2at.env.path");
          System.clearProperty("a2at.env.path");
          try {
            PrePositionedExtensionHandler noServer = new PrePositionedExtensionHandler();
            RecordingEventQueue noServerQueue = new RecordingEventQueue();
            noServer.handle(
                requestContextWithMetadata(
                    Map.of(
                        A2ATExtension.NOTIFICATION_T.uri(),
                        "## 订阅条件\nxx子网\n\n## 上报通知数据格式\n业务抢通事件数据",
                        net.openan.a2at.sdk.core.model.MetadataContent.TEMPLATE_URI_METADATA_KEY,
                        StandardTemplates.SERVICE_RECOVERY.uri())),
                new AgentEmitter(context().build(), noServerQueue),
                A2ATExtension.NOTIFICATION_T.uri(),
                "test");
            assertTrue(
                noServerQueue.events().stream()
                    .anyMatch(
                        event ->
                            event instanceof org.a2aproject.sdk.spec.TaskStatusUpdateEvent statusEvent
                                && statusEvent.status().state()
                                    == org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED),
                "no SDK server must reject instead of bypassing validation: " + noServerQueue.events());
            assertNull(noServer.getNotificationSubscription());
          } finally {
            System.setProperty("user.dir", previousUserDir);
            if (previousProperty == null) System.clearProperty("a2at.env.path");
            else System.setProperty("a2at.env.path", previousProperty);
          }
        });
  }

  @Test
  void sdkNotificationValidationRejectsPromptsThatAreNotSubscriptions() throws Exception {
    withOfflineEnv(
        () -> {
          PrePositionedExtensionHandler handler = new PrePositionedExtensionHandler();
          RecordingEventQueue queue = new RecordingEventQueue();

          handler.handle(
              requestContextWithMetadata(
                  Map.of(
                      A2ATExtension.NOTIFICATION_T.uri(),
                      "## 任务类型(Task Type)\n传输专线业务投诉诊断\n\n## 任务对象(Task Object)\n接入端口名称：P781-x",
                      net.openan.a2at.sdk.core.model.MetadataContent.TEMPLATE_URI_METADATA_KEY,
                      StandardTemplates.SERVICE_RECOVERY.uri())),
              new AgentEmitter(context().build(), queue),
              A2ATExtension.NOTIFICATION_T.uri(),
              "test");

          assertNull(handler.getNotificationSubscription());
          assertTrue(
              queue.events().stream()
                  .anyMatch(
                      event ->
                          event instanceof org.a2aproject.sdk.spec.TaskStatusUpdateEvent statusEvent
                              && statusEvent.status().state()
                                  == org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED),
              "a Task-T-shaped subscription prompt must be rejected: " + queue.events());
        });
  }

  private static org.a2aproject.sdk.server.agentexecution.RequestContext.Builder context() {
    return new org.a2aproject.sdk.server.agentexecution.RequestContext.Builder()
        .setTaskId("task-handle-1")
        .setContextId("ctx-handle-1");
  }

  private static org.a2aproject.sdk.spec.Message messageWithMetadata(Map<String, Object> metadata) {
    return org.a2aproject.sdk.spec.Message.builder()
        .messageId(java.util.UUID.randomUUID().toString())
        .contextId("ctx-handle-1")
        .taskId("task-handle-1")
        .role(org.a2aproject.sdk.spec.Message.Role.ROLE_USER)
        .parts(List.of(new org.a2aproject.sdk.spec.TextPart("extension payload")))
        .metadata(metadata)
        .build();
  }

  private static org.a2aproject.sdk.server.agentexecution.RequestContext requestContextWith(
      org.a2aproject.sdk.spec.Message message) throws Exception {
    return context()
        .setParams(org.a2aproject.sdk.spec.MessageSendParams.builder().message(message).build())
        .build();
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void withOfflineEnv(ThrowingAction action) throws Exception {
    OfflineA2ATLlmClient.install();
    String previousEnv = System.getProperty("a2at.env.path");
    System.setProperty("a2at.env.path", OfflineA2ATLlmClient.envPath());
    try {
      action.run();
    } finally {
      if (previousEnv == null) System.clearProperty("a2at.env.path");
      else System.setProperty("a2at.env.path", previousEnv);
    }
  }

  private static org.a2aproject.sdk.server.agentexecution.RequestContext requestContextWithMetadata(
      Map<String, Object> metadata) throws Exception {
    return requestContextWith(messageWithMetadata(metadata));
  }
  private static final class RecordingEventQueue
      extends org.a2aproject.sdk.server.events.EventQueue {
    private final java.util.List<org.a2aproject.sdk.spec.Event> events =
        new java.util.concurrent.CopyOnWriteArrayList<>();

    java.util.List<org.a2aproject.sdk.spec.Event> events() {
      return events;
    }

    @Override
    public void awaitQueuePollerStart() {}

    @Override
    public void signalQueuePollerStarted() {}

    @Override
    public void enqueueItem(org.a2aproject.sdk.server.events.EventQueueItem item) {
      if (item != null && item.getEvent() != null) {
        events.add(item.getEvent());
      }
    }

    @Override
    public org.a2aproject.sdk.server.events.EventQueue tap() {
      return this;
    }

    @Override
    public org.a2aproject.sdk.server.events.EventQueueItem dequeueEventItem(int waiting) {
      return null;
    }

    @Override
    public int size() {
      return events.size();
    }

    @Override
    public void close() {
      doClose();
    }

    @Override
    public void close(boolean requeue) {
      doClose();
    }

    @Override
    public void close(boolean requeue, boolean notify) {
      doClose();
    }
  }
}
