/*
 *  Copyright (c) 2025 Think-it GmbH
 *
 *  This program and the accompanying materials are made available under the
 *  terms of the Apache License, Version 2.0 which is available at
 *  https://www.apache.org/licenses/LICENSE-2.0
 *
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Contributors:
 *       Think-it GmbH - initial API and implementation
 *       Fraunhofer-Gesellschaft zur Förderung der angewandten Forschung e.V. - data flow properties
 *       Fraunhofer-Gesellschaft zur Förderung der angewandten Forschung e.V. - introduce DataFlowStatusMessage
 *
 */

package org.eclipse.dataplane;

import org.eclipse.dataplane.domain.DataAddress;
import org.eclipse.dataplane.domain.Result;
import org.eclipse.dataplane.domain.controlplane.ControlPlane;
import org.eclipse.dataplane.domain.dataflow.DataFlow;
import org.eclipse.dataplane.domain.dataflow.DataFlowPrepareMessage;
import org.eclipse.dataplane.domain.dataflow.DataFlowResumeMessage;
import org.eclipse.dataplane.domain.dataflow.DataFlowStartMessage;
import org.eclipse.dataplane.domain.dataflow.DataFlowStartedNotificationMessage;
import org.eclipse.dataplane.domain.dataflow.DataFlowStatusMessage;
import org.eclipse.dataplane.domain.dataflow.DataFlowStatusResponseMessage;
import org.eclipse.dataplane.domain.dataflow.DataFlowSuspendMessage;
import org.eclipse.dataplane.domain.dataflow.DataFlowTerminateMessage;
import org.eclipse.dataplane.domain.registration.Authorization;
import org.eclipse.dataplane.domain.registration.AuthorizationProfile;
import org.eclipse.dataplane.domain.registration.ControlPlaneRegistrationMessage;
import org.eclipse.dataplane.domain.registration.DataPlaneRegistrationMessage;
import org.eclipse.dataplane.exception.AuthorizationNotSupported;
import org.eclipse.dataplane.exception.ControlPlaneNotRegistered;
import org.eclipse.dataplane.exception.DataFlowAccessDenied;
import org.eclipse.dataplane.exception.DataFlowNotifyControlPlaneFailed;
import org.eclipse.dataplane.exception.DataplaneNotRegistered;
import org.eclipse.dataplane.exception.ResourceNotFoundException;
import org.eclipse.dataplane.exception.UnauthorizedException;
import org.eclipse.dataplane.logic.OnCompleted;
import org.eclipse.dataplane.logic.OnPrepare;
import org.eclipse.dataplane.logic.OnResume;
import org.eclipse.dataplane.logic.OnStart;
import org.eclipse.dataplane.logic.OnStarted;
import org.eclipse.dataplane.logic.OnSuspend;
import org.eclipse.dataplane.logic.OnTerminate;
import org.eclipse.dataplane.store.ControlPlaneStore;
import org.eclipse.dataplane.store.DataFlowStore;
import org.eclipse.dataplane.store.InMemoryControlPlaneStore;
import org.eclipse.dataplane.store.InMemoryDataFlowStore;
import org.eclipse.dataplane.store.Stores;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static jakarta.ws.rs.core.HttpHeaders.AUTHORIZATION;
import static tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES;

public class Dataplane {

    private final ObjectMapper objectMapper = JsonMapper.builder()
            .configure(FAIL_ON_UNKNOWN_PROPERTIES, false)
            .changeDefaultPropertyInclusion(incl -> incl.withValueInclusion(NON_NULL))
            .build();
    private DataFlowStore dataFlowStore = new InMemoryDataFlowStore(objectMapper);
    private ControlPlaneStore controlPlaneStore = new InMemoryControlPlaneStore(objectMapper);
    private String id;
    private URI endpoint;
    private AuthorizationProfile authorizationProfile;
    private final Set<String> profiles = new HashSet<>();
    private final Set<String> labels = new HashSet<>();

    private OnPrepare onPrepare = dataFlow -> Result.failure(new UnsupportedOperationException("onPrepare is not implemented"));
    private OnStart onStart = dataFlow -> Result.failure(new UnsupportedOperationException("onStart is not implemented"));
    private OnTerminate onTerminate = dataFlow -> Result.failure(new UnsupportedOperationException("onTerminate is not implemented"));
    private OnSuspend onSuspend = dataFlow -> Result.failure(new UnsupportedOperationException("onSuspend is not implemented"));
    private OnResume onResume = dataFlow -> Result.failure(new UnsupportedOperationException("onResume is not implemented"));
    private OnStarted onStarted = dataFlow -> Result.failure(new UnsupportedOperationException("onStarted is not implemented"));
    private OnCompleted onCompleted = dataFlow -> Result.failure(new UnsupportedOperationException("onCompleted is not implemented"));

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final Map<String, Authorization> authorizations = new HashMap<>();

    public static Builder newInstance() {
        return new Builder();
    }

    public Result<DataFlow> getById(String dataFlowId) {
        return dataFlowStore.findById(dataFlowId);
    }

    public Result<Void> save(DataFlow dataFlow) {
        return dataFlowStore.save(dataFlow);
    }

    /**
     * Return the status of the data flow, after verifying that it belongs to the requesting control plane.
     *
     * @param controlplaneId id of the requesting control plane.
     * @param dataFlowId the data flow id.
     * @return the status, or a failure if the data flow does not exist or belongs to another control plane.
     */
    public Result<DataFlowStatusResponseMessage> status(String controlplaneId, String dataFlowId) {
        return verifyOwnership(controlplaneId, dataFlowId).compose(v -> status(dataFlowId));
    }

    public Result<DataFlowStatusResponseMessage> status(String dataFlowId) {
        return dataFlowStore.findById(dataFlowId)
                .map(f -> new DataFlowStatusResponseMessage(f.getId(), f.getState().name()));
    }

    public Result<DataFlowStatusMessage> prepare(String controlplaneId, DataFlowPrepareMessage message) {
        return getControlPlane(controlplaneId)
                .map(controlPlane -> DataFlow.newInstance()
                        .id(message.dataFlowId())
                        .state(DataFlow.State.INITIATING)
                        .labels(message.labels())
                        .metadata(message.metadata())
                        .callbackAddress(controlPlane.getEndpoint())
                        .profile(message.profile())
                        .datasetId(message.datasetId())
                        .agreementId(message.agreementId())
                        .participantId(message.participantId())
                        .counterPartyId(message.counterPartyId())
                        .dataspaceContext(message.dataspaceContext())
                        .controlplaneId(controlplaneId)
                        .type(DataFlow.Type.CONSUMER)
                        .build()
                )
                .compose(initialDataFlow -> onPrepare.action(initialDataFlow))
                .compose(dataFlow -> {
                    if (dataFlow.isInitiating()) {
                        dataFlow.transitionToPrepared();
                    }

                    DataFlowStatusMessage response;
                    if (dataFlow.isPrepared() && dataFlow.isPush()) {
                        response = new DataFlowStatusMessage(dataFlow.getId(), dataFlow.getState().name(), dataFlow.getDataAddress(), null);
                    } else {
                        response = new DataFlowStatusMessage(dataFlow.getId(), dataFlow.getState().name(), null, null);
                    }

                    return save(dataFlow).map(it -> response);
                });
    }

    public Result<DataFlowStatusMessage> start(String controlplaneId, DataFlowStartMessage message) {
        return getControlPlane(controlplaneId)
                .map(controlPlane -> DataFlow.newInstance()
                        .id(message.dataFlowId())
                        .state(DataFlow.State.INITIATING)
                        .labels(message.labels())
                        .metadata(message.metadata())
                        .dataAddress(message.dataAddress())
                        .callbackAddress(controlPlane.getEndpoint())
                        .profile(message.profile())
                        .datasetId(message.datasetId())
                        .agreementId(message.agreementId())
                        .participantId(message.participantId())
                        .counterPartyId(message.counterPartyId())
                        .dataspaceContext(message.dataspaceContext())
                        .controlplaneId(controlplaneId)
                        .type(DataFlow.Type.PROVIDER)
                        .build()
                )
                .compose(initialDataFlow -> onStart.action(initialDataFlow))
                .compose(dataFlow -> {
                    if (dataFlow.isInitiating()) {
                        dataFlow.transitionToStarted();
                    }

                    DataFlowStatusMessage response;
                    if (dataFlow.isStarted() && dataFlow.isPull()) {
                        response = new DataFlowStatusMessage(dataFlow.getId(), dataFlow.getState().name(), dataFlow.getDataAddress(), null);
                    } else {
                        response = new DataFlowStatusMessage(dataFlow.getId(), dataFlow.getState().name(), null, null);
                    }
                    return save(dataFlow).map(it -> response);
                });
    }

    /**
     * Suspend the data flow, after verifying that it belongs to the requesting control plane.
     *
     * @param controlplaneId id of the requesting control plane.
     * @param flowId the data flow id.
     * @param message the suspend message.
     * @return a failure if the data flow does not exist, belongs to another control plane, or could not be suspended.
     */
    public Result<Void> suspend(String controlplaneId, String flowId, DataFlowSuspendMessage message) {
        return verifyOwnership(controlplaneId, flowId).compose(v -> suspend(flowId, message));
    }

    public Result<Void> suspend(String flowId, DataFlowSuspendMessage message) {
        return dataFlowStore.findById(flowId)
                .map(dataFlow -> {
                    dataFlow.transitionToSuspended(message.reason());
                    return dataFlow;
                })
                .compose(onSuspend::action)
                .compose(dataFlowStore::save)
                .map(it -> null);
    }

    /**
     * Resume the data flow, after verifying that it belongs to the requesting control plane.
     *
     * @param controlplaneId id of the requesting control plane.
     * @param flowId the data flow id.
     * @param message the resume message.
     * @return the status, or a failure if the data flow does not exist, belongs to another control plane, or could not be resumed.
     */
    public Result<DataFlowStatusMessage> resume(String controlplaneId, String flowId, DataFlowResumeMessage message) {
        return verifyOwnership(controlplaneId, flowId).compose(v -> resume(flowId, message));
    }

    public Result<DataFlowStatusMessage> resume(String flowId, DataFlowResumeMessage message) {
        return dataFlowStore.findById(flowId)
                .map(dataFlow -> {
                    if (message.dataAddress() != null) {
                        dataFlow.setDataAddress(message.dataAddress());
                    }
                    return dataFlow;
                })
                .compose(onResume::action)
                .compose(dataFlow -> {
                    dataFlow.transitionToStarted();

                    var dataAddress = getDataAddressForResume(dataFlow);
                    var response = new DataFlowStatusMessage(flowId, dataFlow.getState().name(), dataAddress, null);

                    return save(dataFlow).map(it -> response);
                });
    }

    /**
     * Terminate the data flow, after verifying that it belongs to the requesting control plane.
     *
     * @param controlplaneId id of the requesting control plane.
     * @param dataFlowId the data flow id.
     * @param message the terminate message.
     * @return a failure if the data flow does not exist, belongs to another control plane, or could not be terminated.
     */
    public Result<Void> terminate(String controlplaneId, String dataFlowId, DataFlowTerminateMessage message) {
        return verifyOwnership(controlplaneId, dataFlowId).compose(v -> terminate(dataFlowId, message));
    }

    public Result<Void> terminate(String dataFlowId, DataFlowTerminateMessage message) {
        return dataFlowStore.findById(dataFlowId)
                .map(dataFlow -> {
                    dataFlow.transitionToTerminated(message.reason());
                    return dataFlow;
                })
                .compose(onTerminate::action)
                .compose(dataFlowStore::save)
                .map(it -> null);
    }

    /**
     * Notify the control plane that the data flow has been prepared.
     *
     * @param dataFlowId the data flow id.
     */
    public Result<Void> notifyPrepared(String dataFlowId, OnPrepare onPrepare) {
        return dataFlowStore.findById(dataFlowId)
                .compose(onPrepare::action)
                .compose(dataFlow -> {
                    dataFlow.transitionToPrepared();
                    var message = new DataFlowStatusMessage(dataFlowId, dataFlow.getState().name(), dataFlow.getDataAddress(), null);

                    return notifyControlPlane("prepared", dataFlow, message);

                });
    }

    /**
     * Notify the control plane that the data flow has been started.
     *
     * @param dataFlowId the data flow id.
     */
    public Result<Void> notifyStarted(String dataFlowId, OnStart onStart) {
        return dataFlowStore.findById(dataFlowId)
                .compose(onStart::action)
                .compose(dataFlow -> {
                    dataFlow.transitionToStarted();

                    var message = new DataFlowStatusMessage(dataFlowId, dataFlow.getState().name(), dataFlow.getDataAddress(), null);

                    return notifyControlPlane("started", dataFlow, message);

                });
    }

    /**
     * Notify the control plane that the data flow has been completed.
     *
     * @param dataFlowId id of the data flow
     */
    public Result<Void> notifyCompleted(String dataFlowId) {
        return dataFlowStore.findById(dataFlowId)
                .compose(dataFlow -> {
                    dataFlow.transitionToCompleted();
                    var message = new DataFlowStatusMessage(dataFlowId, dataFlow.getState().name(), null, null);
                    return notifyControlPlane("completed", dataFlow, message);
                });
    }

    /**
     * Notify the control plane that the data flow failed for some reason
     *
     * @param dataFlowId id of the data flow
     * @param throwable  the error
     */
    public Result<Void> notifyErrored(String dataFlowId, Throwable throwable) {
        return dataFlowStore.findById(dataFlowId)
                .compose(dataFlow -> {
                    dataFlow.transitionToTerminated(throwable.getMessage());

                    var message = new DataFlowStatusMessage(dataFlowId, dataFlow.getState().name(), null, throwable.getMessage());

                    return notifyControlPlane("errored", dataFlow, message);
                });
    }

    /**
     * Received notification that the flow has been started, after verifying that it belongs to the requesting control plane.
     *
     * @param controlplaneId id of the requesting control plane.
     * @param flowId id of the data flow.
     * @param startedNotificationMessage the started notification message.
     * @return a failure if the data flow does not exist, belongs to another control plane, or could not be started.
     */
    public Result<Void> started(String controlplaneId, String flowId, DataFlowStartedNotificationMessage startedNotificationMessage) {
        return verifyOwnership(controlplaneId, flowId).compose(v -> started(flowId, startedNotificationMessage));
    }

    public Result<Void> started(String flowId, DataFlowStartedNotificationMessage startedNotificationMessage) {
        return dataFlowStore.findById(flowId)
                .map(dataFlow -> {
                    dataFlow.setDataAddress(startedNotificationMessage.dataAddress());
                    return dataFlow;
                })
                .compose(onStarted::action)
                .compose(dataFlow -> {
                    dataFlow.transitionToStarted();
                    return save(dataFlow);
                });
    }

    /**
     * Received notification that the flow has been completed, after verifying that it belongs to the requesting control plane.
     *
     * @param controlplaneId id of the requesting control plane.
     * @param flowId id of the data flow.
     * @return a failure if the data flow does not exist, belongs to another control plane, or could not be completed.
     */
    public Result<Void> completed(String controlplaneId, String flowId) {
        return verifyOwnership(controlplaneId, flowId).compose(v -> completed(flowId));
    }

    /**
     * Received notification that the flow has been completed
     *
     * @param flowId id of the data flow
     * @return result indicating whether data flow was completed successfully
     */
    public Result<Void> completed(String flowId) {
        return dataFlowStore.findById(flowId).compose(onCompleted::action)
                .compose(dataFlow -> {
                    dataFlow.transitionToCompleted();
                    return save(dataFlow);
                });
    }

    public Result<String> extractControlplaneId(String authorizationHeader) {
        return authorizations.values().stream()
                .map(authorization -> authorization.extractCallerId(authorizationHeader))
                .filter(Result::succeeded).findFirst()
                .orElseGet(() -> Result.failure(new UnauthorizedException("Authorization method not recognized")));
    }

    public Result<Void> registerOn(String controlPlaneEndpoint) {

        var message = new DataPlaneRegistrationMessage(id, endpoint, profiles, labels, authorizationProfile);

        return toJson(message)
                .map(body -> HttpRequest.newBuilder()
                        .uri(URI.create(controlPlaneEndpoint + "/dataplanes"))
                        .header("content-type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body))
                        .build()
                )
                .compose(request -> {
                    var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() == 200) {
                        return Result.success();
                    } else {
                        return Result.failure(new DataplaneNotRegistered(response.body()));
                    }
                });
    }

    private Result<Void> verifyOwnership(String controlplaneId, String dataFlowId) {
        return dataFlowStore.findById(dataFlowId)
                .compose(dataFlow -> {
                    if (Objects.equals(controlplaneId, dataFlow.getControlplaneId())) {
                        return Result.success();
                    }
                    return Result.failure(new DataFlowAccessDenied(controlplaneId, dataFlowId));
                });
    }

    private Result<ControlPlane> getControlPlane(String controlplaneId) {
        var controlPlaneById = controlPlaneStore.findById(controlplaneId);
        if (controlPlaneById.failed()) {
            return Result.failure(new ControlPlaneNotRegistered(controlplaneId));
        }
        return controlPlaneById;
    }

    private DataAddress getDataAddressForResume(DataFlow dataFlow) {
        if (dataFlow.isPull() && dataFlow.getType() == DataFlow.Type.PROVIDER) {
            return dataFlow.getDataAddress();
        }
        if (dataFlow.isPush() && dataFlow.getType() == DataFlow.Type.CONSUMER) {
            return dataFlow.getDataAddress();
        }
        return null;
    }

    private Result<Void> notifyControlPlane(String action, DataFlow dataFlow, Object message) {
        return toJson(message)
                .map(body -> {
                    var endpoint = dataFlow.callbackEndpointFor(action);
                    var requestBuilder = HttpRequest.newBuilder()
                            .uri(endpoint)
                            .header("content-type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body));

                    getControlPlane(dataFlow.getControlplaneId())
                            .compose(controlPlane -> {
                                var authorizationProfile = controlPlane.getAuthorization();
                                if (authorizationProfile != null) {
                                    var authorization = authorizations.get(authorizationProfile.getType());
                                    return authorization.authorizationHeader(authorizationProfile);
                                }
                                return Result.failure(new ResourceNotFoundException("ControlPlane has no authorization"));
                            })
                            .onSuccess(authorizationHeader -> requestBuilder.header(AUTHORIZATION, authorizationHeader));

                    return httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
                })
                .compose(response -> {
                    var successful = response.statusCode() >= 200 && response.statusCode() < 300;
                    if (successful) {
                        return save(dataFlow);
                    }

                    return Result.failure(new DataFlowNotifyControlPlaneFailed(action, response));
                });
    }

    private Result<String> toJson(Object message) {
        try {
            return Result.success(objectMapper.writeValueAsString(message));
        } catch (JacksonException e) {
            return Result.failure(e);
        }
    }

    public ControlPlaneStore controlPlaneStore() {
        return controlPlaneStore;
    }

    public Result<Void> registerControlPlane(ControlPlaneRegistrationMessage message) {
        var authorization = message.authorization();
        if (authorization != null) {
            if (!authorizations.containsKey(authorization.getType())) {
                return Result.failure(new AuthorizationNotSupported(authorization));
            }
        }

        var controlPlane = ControlPlane.newInstance()
                .id(message.controlplaneId())
                .endpoint(message.endpoint())
                .authorization(message.authorization())
                .build();

        return controlPlaneStore.save(controlPlane);
    }

    public Result<Void> deleteControlPlane(String id) {
        return controlPlaneStore.delete(id);
    }

    public static class Builder {

        private final Dataplane dataplane = new Dataplane();

        private Builder() {

        }

        public Dataplane build() {
            if (dataplane.id == null) {
                dataplane.id = UUID.randomUUID().toString();
            }

            return dataplane;
        }

        public Builder id(String id) {
            dataplane.id = id;
            return this;
        }

        public Builder endpoint(URI endpoint) {
            dataplane.endpoint = endpoint;
            return this;
        }

        public Builder authorizationProfile(AuthorizationProfile authorizationProfile) {
            dataplane.authorizationProfile = authorizationProfile;
            return this;
        }

        public Builder profile(String profile) {
            dataplane.profiles.add(profile);
            return this;
        }

        public Builder label(String label) {
            dataplane.labels.add(label);
            return this;
        }

        public Builder stores(Stores stores) {
            dataplane.dataFlowStore = stores.dataFlowStore();
            dataplane.controlPlaneStore = stores.controlPlaneStore();
            return this;
        }

        public Builder onPrepare(OnPrepare onPrepare) {
            dataplane.onPrepare = onPrepare;
            return this;
        }

        public Builder onStart(OnStart onStart) {
            dataplane.onStart = onStart;
            return this;
        }

        public Builder onStarted(OnStarted onStarted) {
            dataplane.onStarted = onStarted;
            return this;
        }

        public Builder onCompleted(OnCompleted onCompleted) {
            dataplane.onCompleted = onCompleted;
            return this;
        }

        public Builder onSuspend(OnSuspend onSuspend) {
            dataplane.onSuspend = onSuspend;
            return this;
        }

        public Builder onResume(OnResume onResume) {
            dataplane.onResume = onResume;
            return this;
        }

        public Builder onTerminate(OnTerminate onTerminate) {
            dataplane.onTerminate = onTerminate;
            return this;
        }

        public Builder registerAuthorization(Authorization authorization) {
            dataplane.authorizations.put(authorization.type(), authorization);
            return this;
        }
    }
}
