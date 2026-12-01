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

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Flow;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.AuthenticatedUser;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.DeleteTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsResult;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

/**
 * Spring treats the A2A request handler's concrete CDI-backed implementation as a bean and fails on
 * its optional injection points, so the starter hides it behind this typed wrapper. The wrapper's
 * whole contract is to forward every A2A operation to the builder-created delegate untouched and
 * return whatever the delegate returned.
 */
class SpringCompatibleRequestHandlerTest {

  private final RequestHandler delegate = mock(RequestHandler.class);
  private final SpringCompatibleRequestHandler handler =
      new SpringCompatibleRequestHandler(delegate);
  private final ServerCallContext context =
      new ServerCallContext(new AuthenticatedUser("waimo"), Map.of(), Set.of());

  @Test
  void theWrapperRefusesToWrapNothing() {
    assertThrows(NullPointerException.class, () -> new SpringCompatibleRequestHandler(null));
  }

  @Test
  void taskOperationsAreForwardedToTheDelegate() throws Exception {
    TaskQueryParams query = TaskQueryParams.builder().id("t1").tenant("").build();
    CancelTaskParams cancel = CancelTaskParams.builder().id("t1").tenant("").build();
    ListTasksParams list = ListTasksParams.builder().contextId("").tenant("").build();
    ListTasksResult listing = ListTasksResult.builder().tasks(List.of()).build();
    Task task =
        Task.builder()
            .id("t1")
            .contextId("")
            .status(new TaskStatus(TaskState.TASK_STATE_SUBMITTED))
            .build();
    when(delegate.onGetTask(any(), any())).thenReturn(task);
    when(delegate.onCancelTask(any(), any())).thenReturn(task);
    when(delegate.onListTasks(any(), any())).thenReturn(listing);

    assertSame(task, handler.onGetTask(query, context));
    assertSame(task, handler.onCancelTask(cancel, context));
    assertSame(listing, handler.onListTasks(list, context));

    verify(delegate).onGetTask(same(query), same(context));
    verify(delegate).onCancelTask(same(cancel), same(context));
    verify(delegate).onListTasks(same(list), same(context));
  }

  @Test
  void messageOperationsAreForwardedToTheDelegate() throws Exception {
    MessageSendParams params =
        MessageSendParams.builder()
            .message(
                Message.builder()
                    .messageId("m1")
                    .role(Message.Role.ROLE_USER)
                    .parts(List.of(new TextPart("diagnose")))
                    .build())
            .build();
    Flow.Publisher<StreamingEventKind> publisher = subscriber -> {};
    TaskIdParams subscribe = TaskIdParams.builder().id("t1").tenant("").build();
    when(delegate.onMessageSend(any(), any())).thenReturn(params.message());
    when(delegate.onMessageSendStream(any(), any())).thenReturn(publisher);
    when(delegate.onSubscribeToTask(any(), any())).thenReturn(publisher);

    assertSame(params.message(), handler.onMessageSend(params, context));
    assertSame(publisher, handler.onMessageSendStream(params, context));
    assertSame(publisher, handler.onSubscribeToTask(subscribe, context));

    verify(delegate).onMessageSend(same(params), same(context));
    verify(delegate).onMessageSendStream(same(params), same(context));
    verify(delegate).onSubscribeToTask(same(subscribe), same(context));
  }

  @Test
  void pushNotificationOperationsAreForwardedToTheDelegate() throws Exception {
    TaskPushNotificationConfig config =
        TaskPushNotificationConfig.builder()
            .id("t1")
            .taskId("t1")
            .url("https://example.org/hook")
            .build();
    GetTaskPushNotificationConfigParams get =
        GetTaskPushNotificationConfigParams.builder().id("t1").taskId("t1").build();
    ListTaskPushNotificationConfigsParams listParams =
        ListTaskPushNotificationConfigsParams.builder().id("t1").build();
    DeleteTaskPushNotificationConfigParams delete =
        DeleteTaskPushNotificationConfigParams.builder().id("t1").taskId("t1").build();
    ListTaskPushNotificationConfigsResult listing =
        mock(ListTaskPushNotificationConfigsResult.class);
    when(delegate.onCreateTaskPushNotificationConfig(any(), any())).thenReturn(config);
    when(delegate.onGetTaskPushNotificationConfig(any(), any())).thenReturn(config);
    when(delegate.onListTaskPushNotificationConfigs(any(), any())).thenReturn(listing);

    assertSame(config, handler.onCreateTaskPushNotificationConfig(config, context));
    assertSame(config, handler.onGetTaskPushNotificationConfig(get, context));
    assertSame(listing, handler.onListTaskPushNotificationConfigs(listParams, context));
    handler.onDeleteTaskPushNotificationConfig(delete, context);
    handler.authorizeTaskAccess("t1", context, TaskOperation.SUBSCRIBE_TO_TASK);

    verify(delegate).onCreateTaskPushNotificationConfig(same(config), same(context));
    verify(delegate).onGetTaskPushNotificationConfig(same(get), same(context));
    verify(delegate).onListTaskPushNotificationConfigs(same(listParams), same(context));
    verify(delegate).onDeleteTaskPushNotificationConfig(same(delete), same(context));
    verify(delegate)
        .authorizeTaskAccess(same("t1"), same(context), same(TaskOperation.SUBSCRIBE_TO_TASK));
  }
}
