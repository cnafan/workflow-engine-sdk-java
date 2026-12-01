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

package dev.openan.workflow.engine.examples.negotiation;

import static org.junit.jupiter.api.Assertions.*;

import dev.openan.workflow.engine.client.*;
import dev.openan.workflow.engine.examples.demo.SpnCasePrompts;
import dev.openan.workflow.engine.examples.testsupport.OfflineA2ATLlmClient;
import dev.openan.workflow.engine.examples.util.A2ATInitialization;
import dev.openan.workflow.engine.model.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.openan.a2at.sdk.client.A2ATClient;
import net.openan.a2at.sdk.core.model.*;
import net.openan.a2at.sdk.negotiation.content.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class NegotiationStrategyTest {
  private String env;

  @BeforeEach
  void configure() throws Exception {
    OfflineA2ATLlmClient.install();
    env = java.nio.file.Path.of(getClass().getResource("/a2at-e2e.env").toURI()).toString();
  }

  @Test
  void twoCitiesUseTheirOwnInputs() {
    String first = answer(SpnCasePrompts.privateLineComplaintData());
    String second = answer(SpnCasePrompts.privateLineComplaintDataCity2());
    assertTrue(first.contains("P781-"));
    assertTrue(second.contains("P882-"));
    assertNotEquals(first, second);
  }

  @Test
  void missingInformationSendsAbortWithoutInventingPort() {
    var reply =
        assertInstanceOf(
            NegotiationReply.Send.class,
            new NegotiationStrategy(env)
                .resolve(request(SpnCasePrompts.privateLineComplaintDataBlankObject()))
                .join());
    var received = new ReceivedMessage(reply.content(), Map.of(), List.of());
    assertEquals(NegotiationPerformative.ABORT, A2atMessages.contextOf(received).performative());
  }

  @Test
  void hostDisclosurePolicyUsesSdkReject() {
    var strategy =
        new NegotiationStrategy(env) {
          @Override
          protected boolean mayProvideField(TaskRequest task, String fieldName) {
            return false;
          }
        };
    var reply =
        assertInstanceOf(
            NegotiationReply.Send.class,
            strategy.resolve(request(SpnCasePrompts.privateLineComplaintData())).join());
    assertEquals(
        NegotiationPerformative.REJECT,
        A2atMessages.contextOf(new ReceivedMessage(reply.content(), Map.of(), List.of()))
            .performative());
    assertTrue(
        reply
            .content()
            .metadata()
            .get(A2ATExtension.NEGOTIATION_T.uri())
            .toString()
            .contains("业务策略不允许提供"));
  }

  @Test
  void llmDescriptionParaphraseCannotRenameTheRequestedField() {
    var reply =
        assertInstanceOf(
            NegotiationReply.Send.class,
            new NegotiationStrategy(env)
                .resolve(
                    request(
                        SpnCasePrompts.privateLineComplaintData(),
                        List.of(new NegotiationItem("任务对象", "请提供本地市实际接入端口名称"))))
                .join());
    assertEquals(
        NegotiationPerformative.ACCEPT,
        A2atMessages.contextOf(new ReceivedMessage(reply.content(), Map.of(), List.of()))
            .performative());
    String prompt = reply.content().metadata().get(A2ATExtension.NEGOTIATION_T.uri()).toString();
    assertTrue(prompt.contains("任务对象："));
    assertTrue(prompt.contains("P781-"));
    assertFalse(prompt.contains("任务上下文："));
  }

  @Test
  void unknownLiteralItemCannotBeReplacedByARecognizableDescription() {
    var reply =
        assertInstanceOf(
            NegotiationReply.Send.class,
            new NegotiationStrategy(env)
                .resolve(
                    request(
                        SpnCasePrompts.privateLineComplaintData(),
                        List.of(new NegotiationItem("其他用户的信息", "本地市实际接入端口名称"))))
                .join());
    assertEquals(
        NegotiationPerformative.ABORT,
        A2atMessages.contextOf(new ReceivedMessage(reply.content(), Map.of(), List.of()))
            .performative());
  }

  private String answer(Map<String, Object> input) {
    var reply =
        assertInstanceOf(
            NegotiationReply.Send.class,
            new NegotiationStrategy(env).resolve(request(input)).join());
    return (String) reply.content().metadata().get(A2ATExtension.NEGOTIATION_T.uri());
  }

  private NegotiationRequest request(Map<String, Object> input) {
    return request(
        input,
        List.of(new NegotiationItem("接入端口名称", "补充实际端口"), new NegotiationItem("投诉分类", "补充实际分类")));
  }

  private NegotiationRequest request(Map<String, Object> input, List<NegotiationItem> items) {
    var generated = proposePrompt(items);
    var received =
        new ReceivedMessage(A2atMessages.from(generated, List.of()), Map.of(), List.of());
    return new NegotiationRequest(
        TaskRequest.builder()
            .taskId(UUID.randomUUID().toString())
            .agentName("city")
            .input(BusinessInput.data(input))
            .build(),
        MessageContent.text("diagnose"),
        received,
        List.of(),
        java.time.Duration.ofSeconds(10));
  }

  private MetadataContent proposePrompt(List<NegotiationItem> items) {
    var sdk = A2ATInitialization.create(() -> new A2ATClient(java.nio.file.Path.of(env)));
    return sdk.generateNegotiationProposePromptFromData(
        new NegotiationProposeData(
            new NegotiationContext(
                UUID.randomUUID().toString(), 1, 3, NegotiationPerformative.PROPOSE),
            new InformationProposeContent(items, "AND")),
        StandardTemplates.INFORMATION_NEGOTIATION_PROPOSE.uri());
  }

  private NegotiationRequest requestWithMetadata(
      Map<String, Object> messageMetadata,
      Map<String, Object> taskMetadata,
      List<org.a2aproject.sdk.spec.Artifact> artifacts,
      dev.openan.workflow.engine.model.TaskRequest taskRequest) {
    var content = new MessageContent(List.of(), messageMetadata, java.util.Set.of());
    var received = new ReceivedMessage(content, taskMetadata, artifacts);
    return new NegotiationRequest(
        taskRequest, MessageContent.text("diagnose"), received, List.of(),
        java.time.Duration.ofSeconds(10));
  }

  @Test
  void negotiationContentIsFoundInTaskMetadataWhenTheMessageCarriesNone() {
    var metadata = new LinkedHashMap<>(proposePrompt(List.of(new NegotiationItem("接入端口名称", "x")))
        .buildMetadataContent());
    var taskRequest =
        TaskRequest.builder()
            .taskId(UUID.randomUUID().toString())
            .agentName("city")
            .input(BusinessInput.data(SpnCasePrompts.privateLineComplaintData()))
            .build();
    var negotiation = requestWithMetadata(Map.of(), metadata, List.of(), taskRequest);

    var reply =
        assertInstanceOf(
            NegotiationReply.Send.class,
            new NegotiationStrategy(env).resolve(negotiation).join());

    assertEquals(
        NegotiationPerformative.ACCEPT,
        A2atMessages.contextOf(new ReceivedMessage(reply.content(), Map.of(), List.of()))
            .performative());
  }

  @Test
  void negotiationContentIsFoundInArtifactMetadataAsLastResort() {
    var metadata = new LinkedHashMap<>(proposePrompt(List.of(new NegotiationItem("接入端口名称", "x")))
        .buildMetadataContent());
    var artifact =
        org.a2aproject.sdk.spec.Artifact.builder()
            .artifactId("propose-1")
            .name("proposal")
            .parts(List.of(new org.a2aproject.sdk.spec.TextPart("proposal carrier")))
            .metadata(metadata)
            .build();
    var taskRequest =
        TaskRequest.builder()
            .taskId(UUID.randomUUID().toString())
            .agentName("city")
            .input(BusinessInput.data(SpnCasePrompts.privateLineComplaintData()))
            .build();
    var negotiation = requestWithMetadata(Map.of(), Map.of(), List.of(artifact), taskRequest);

    var reply =
        assertInstanceOf(
            NegotiationReply.Send.class,
            new NegotiationStrategy(env).resolve(negotiation).join());

    assertEquals(
        NegotiationPerformative.ACCEPT,
        A2atMessages.contextOf(new ReceivedMessage(reply.content(), Map.of(), List.of()))
            .performative());
  }

  @Test
  void missingNegotiationContentFailsFastInsteadOfGuessing() {
    var metadata =
        new LinkedHashMap<>(
            proposePrompt(List.of(new NegotiationItem("接入端口名称", "x"))).buildMetadataContent());
    metadata.remove(A2ATExtension.NEGOTIATION_T.uri());
    var taskRequest =
        TaskRequest.builder()
            .taskId(UUID.randomUUID().toString())
            .agentName("city")
            .input(BusinessInput.data(SpnCasePrompts.privateLineComplaintData()))
            .build();
    var negotiation = requestWithMetadata(metadata, Map.of(), List.of(), taskRequest);

    CompletionException error =
        assertThrows(CompletionException.class, () -> new NegotiationStrategy(env).resolve(negotiation).join());

    assertInstanceOf(IllegalArgumentException.class, error.getCause());
    assertTrue(error.getCause().getMessage().contains("Missing negotiation content"));
  }

  @Test
  void nonProposeTemplatesAreAbortedInsteadOfBeingInterpreted() {
    var metadata = new LinkedHashMap<>(proposePrompt(List.of(new NegotiationItem("接入端口名称", "x")))
        .buildMetadataContent());
    metadata.put(
        net.openan.a2at.sdk.core.model.MetadataContent.TEMPLATE_URI_METADATA_KEY,
        StandardTemplates.NEGOTIATION_ABORT.uri());
    var taskRequest =
        TaskRequest.builder()
            .taskId(UUID.randomUUID().toString())
            .agentName("city")
            .input(BusinessInput.data(SpnCasePrompts.privateLineComplaintData()))
            .build();
    var negotiation = requestWithMetadata(metadata, Map.of(), List.of(), taskRequest);

    var reply =
        assertInstanceOf(
            NegotiationReply.Send.class,
            new NegotiationStrategy(env).resolve(negotiation).join());

    assertEquals(
        NegotiationPerformative.ABORT,
        A2atMessages.contextOf(new ReceivedMessage(reply.content(), Map.of(), List.of()))
            .performative());
  }

  @Test
  void tasksWithoutVerifiableStructuredInputAbortTheNegotiation() {
    var negotiation = request(SpnCasePrompts.privateLineComplaintData()) ;
    // A request whose TaskRequest has neither business input nor a known city must abort.
    var unknownTask =
        new NegotiationRequest(
            TaskRequest.builder().taskId(UUID.randomUUID().toString()).agentName("unknown-omc").build(),
            MessageContent.text("diagnose"),
            negotiation.received(),
            List.of(),
            java.time.Duration.ofSeconds(10));

    var reply =
        assertInstanceOf(
            NegotiationReply.Send.class, new NegotiationStrategy(env).resolve(unknownTask).join());

    assertEquals(
        NegotiationPerformative.ABORT,
        A2atMessages.contextOf(new ReceivedMessage(reply.content(), Map.of(), List.of()))
            .performative());
  }

  @Test
  void hostCanChooseNaturalLanguageOrStructuredTaskGeneration() {
    var sdk = A2ATInitialization.create(() -> new A2ATClient(java.nio.file.Path.of(env)));
    var data = SpnCasePrompts.privateLineComplaintData();
    String text = "请进行投诉诊断。任务对象：" + data.get("任务对象") + "；任务上下文：" + data.get("任务上下文");
    for (var generated :
        List.of(
            sdk.generateTaskPromptFromText(text, StandardTemplates.PRIVATE_LINE_COMPLAINT.uri()),
            sdk.generateTaskPromptFromDataWithSchema(
                data,
                SpnCasePrompts.privateLineComplaintSchema(),
                StandardTemplates.PRIVATE_LINE_COMPLAINT.uri()))) {
      MessageContent content =
          A2atMessages.from(
              generated,
              List.of(new org.a2aproject.sdk.spec.TextPart("business-owned accompanying text")));
      assertEquals(generated.buildMetadataContent(), content.metadata());
      assertEquals(Set.of(A2ATExtension.TASK_T.uri()), content.extensions());
      assertTrue(generated.promptText().contains("P781-"));
    }
  }
}
