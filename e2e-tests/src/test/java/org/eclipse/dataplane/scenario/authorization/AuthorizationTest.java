/*
 *  Copyright (c) 2026 Think-it GmbH
 *
 *  This program and the accompanying materials are made available under the
 *  terms of the Apache License, Version 2.0 which is available at
 *  https://www.apache.org/licenses/LICENSE-2.0
 *
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Contributors:
 *       Think-it GmbH - initial API and implementation
 *
 */

package org.eclipse.dataplane.scenario.authorization;

import io.restassured.response.ValidatableResponse;
import org.eclipse.dataplane.ControlPlane;
import org.eclipse.dataplane.Dataplane;
import org.eclipse.dataplane.DataplaneClient;
import org.eclipse.dataplane.HttpServer;
import org.eclipse.dataplane.authorization.TestAuthorization;
import org.eclipse.dataplane.domain.Result;
import org.eclipse.dataplane.domain.dataflow.DataFlowResumeMessage;
import org.eclipse.dataplane.domain.dataflow.DataFlowStartedNotificationMessage;
import org.eclipse.dataplane.domain.dataflow.DataFlowStatusMessage;
import org.eclipse.dataplane.domain.dataflow.DataFlowSuspendMessage;
import org.eclipse.dataplane.domain.dataflow.DataFlowTerminateMessage;
import org.eclipse.dataplane.domain.registration.ControlPlaneRegistrationMessage;
import org.eclipse.dataplane.exception.DataFlowNotifyControlPlaneFailed;
import org.eclipse.dataplane.port.DataPlaneSignalingApiController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.eclipse.dataplane.MessageFactory.createPrepareMessage;
import static org.eclipse.dataplane.authorization.TestAuthorization.TOKEN_GENERATOR;

public class AuthorizationTest {

    private final HttpServer httpServer = new HttpServer();
    private final TestAuthorization authorization = new TestAuthorization();
    private final ControlPlane controlPlane = ControlPlane.newInstance()
            .authorizationTokenGenerator(() -> TOKEN_GENERATOR.apply("control-plane-id"))
            .build();
    private final Dataplane dataPlane = Dataplane.newInstance()
            .id("data-plane-id")
            .registerAuthorization(authorization)
            .onPrepare(dataFlow -> {
                dataFlow.transitionToPreparing();
                return Result.success(dataFlow);
            })
            .build();

    @BeforeEach
    void setUp() {
        httpServer.start();

        controlPlane.initialize(httpServer, "/data-plane", "/data-plane");

        httpServer.deploy("/data-plane", new DataPlaneSignalingApiController(dataPlane));
    }

    @AfterEach
    void tearDown() {
        httpServer.stop();
    }

    @Test
    void shouldCommunicateWithControlPlaneUsingRegisteredAuthorization() {
        controlPlane.setAuthorizationValidation(requestContext ->
                requestContext.containsHeaderString("Authorization", a -> a.startsWith("data-plane-id")));
        var controlPlaneRegistrationMessage = new ControlPlaneRegistrationMessage(
                "control-plane-id",
                controlPlane.consumerCallbackAddress(),
                TestAuthorization.createAuthorizationProfile("data-plane-id")
        );
        dataPlane.registerControlPlane(controlPlaneRegistrationMessage).orElseThrow(RuntimeException::new);

        var consumerProcessId = "consumer_" + UUID.randomUUID();
        var prepareMessage = createPrepareMessage(consumerProcessId, "FileSystemAsync-PUSH");

        controlPlane.consumerPrepare(prepareMessage).statusCode(202).extract().as(DataFlowStatusMessage.class);

        var notifyPreparedResult = dataPlane.getById(consumerProcessId)
                .compose(dataFlow -> dataPlane.notifyPrepared(consumerProcessId, Result::success));

        assertThat(notifyPreparedResult.succeeded()).isTrue();
    }

    @Test
    void shouldGetUnauthorized_whenControlPlaneIsNotAuthenticated() {
        controlPlane.setAuthorizationValidation(requestContext ->
                requestContext.containsHeaderString("Authorization", a -> a.startsWith("data-plane-id")));
        var controlPlaneRegistrationMessage = new ControlPlaneRegistrationMessage(
                "unmatching-control-plane-id",
                controlPlane.consumerCallbackAddress(),
                TestAuthorization.createAuthorizationProfile("data-plane-id")
        );
        dataPlane.registerControlPlane(controlPlaneRegistrationMessage).orElseThrow(RuntimeException::new);

        var consumerProcessId = "consumer_" + UUID.randomUUID();
        var prepareMessage = createPrepareMessage(consumerProcessId, "FileSystemAsync-PUSH");

        controlPlane.consumerPrepare(prepareMessage).statusCode(401);
    }

    @Test
    void shouldGetUnauthorized_withDataPlaneIsNotAuthenticated() {
        controlPlane.setAuthorizationValidation(requestContext ->
                requestContext.containsHeaderString("Authorization", a -> a.startsWith("unmatching-data-plane-id")));
        var controlPlaneRegistrationMessage = new ControlPlaneRegistrationMessage(
                "control-plane-id",
                controlPlane.consumerCallbackAddress(),
                TestAuthorization.createAuthorizationProfile("data-plane-id")
        );
        dataPlane.registerControlPlane(controlPlaneRegistrationMessage).orElseThrow(RuntimeException::new);

        var consumerProcessId = "consumer_" + UUID.randomUUID();
        var prepareMessage = createPrepareMessage(consumerProcessId, "FileSystemAsync-PUSH");

        controlPlane.consumerPrepare(prepareMessage).statusCode(202).extract().as(DataFlowStatusMessage.class);

        var notifyPreparedResult = dataPlane.getById(consumerProcessId)
                .compose(dataFlow -> dataPlane.notifyPrepared(consumerProcessId, Result::success));

        assertThat(notifyPreparedResult.failed()).isTrue();
        assertThat(notifyPreparedResult.getException()).isInstanceOfSatisfying(DataFlowNotifyControlPlaneFailed.class, e -> {
            assertThat(e.getResponse().statusCode()).isEqualTo(401);
        });
    }

    @ParameterizedTest
    @MethodSource("dataFlowEndpoints")
    void shouldGetUnauthorized_whenDataFlowEndpointIsCalledWithoutAuthorization(BiFunction<DataplaneClient, String, ValidatableResponse> call) {
        var dataFlowId = prepareDataFlowOwnedByControlPlane();
        var unauthenticatedClient = new DataplaneClient(dataPlaneBaseUri(), null);

        call.apply(unauthenticatedClient, dataFlowId).statusCode(401);
    }

    @ParameterizedTest
    @MethodSource("dataFlowEndpoints")
    void shouldGetForbidden_whenDataFlowBelongsToAnotherControlPlane(BiFunction<DataplaneClient, String, ValidatableResponse> call) {
        var dataFlowId = prepareDataFlowOwnedByControlPlane();
        var otherControlPlaneClient = new DataplaneClient(dataPlaneBaseUri(), () -> TOKEN_GENERATOR.apply("other-control-plane-id"));

        call.apply(otherControlPlaneClient, dataFlowId).statusCode(403);

        assertThat(dataPlane.getById(dataFlowId).getContent().getState().name()).isEqualTo("PREPARING");
    }

    private static Stream<Named<BiFunction<DataplaneClient, String, ValidatableResponse>>> dataFlowEndpoints() {
        return Stream.of(
                named("suspend", (client, id) -> client.suspend(id, new DataFlowSuspendMessage(UUID.randomUUID().toString(), "reason"))),
                named("resume", (client, id) -> client.resume(id, new DataFlowResumeMessage(UUID.randomUUID().toString(), id, null))),
                named("terminate", (client, id) -> client.terminate(id, new DataFlowTerminateMessage(UUID.randomUUID().toString(), "reason"))),
                named("started", (client, id) -> client.started(id, new DataFlowStartedNotificationMessage(UUID.randomUUID().toString(), null))),
                named("completed", DataplaneClient::completed),
                named("status", DataplaneClient::status)
        );
    }

    private String prepareDataFlowOwnedByControlPlane() {
        var controlPlaneRegistrationMessage = new ControlPlaneRegistrationMessage(
                "control-plane-id",
                controlPlane.consumerCallbackAddress(),
                TestAuthorization.createAuthorizationProfile("data-plane-id")
        );
        dataPlane.registerControlPlane(controlPlaneRegistrationMessage).orElseThrow(RuntimeException::new);

        var consumerProcessId = "consumer_" + UUID.randomUUID();
        controlPlane.consumerPrepare(createPrepareMessage(consumerProcessId, "FileSystemAsync-PUSH")).statusCode(202);
        return consumerProcessId;
    }

    private String dataPlaneBaseUri() {
        return "http://localhost:%d/data-plane".formatted(httpServer.port());
    }

}
