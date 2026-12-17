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

package org.eclipse.dataplane.scenario;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.Ed25519Signer;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.OctetKeyPair;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.OctetKeyPairGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Response;
import org.eclipse.dataplane.ControlPlane;
import org.eclipse.dataplane.Dataplane;
import org.eclipse.dataplane.HttpServer;
import org.eclipse.dataplane.domain.Result;
import org.eclipse.dataplane.domain.registration.AuthorizationProfile;
import org.eclipse.dataplane.domain.registration.ControlPlaneRegistrationMessage;
import org.eclipse.dataplane.domain.registration.Oauth2TokenExchangeAuthorization;
import org.eclipse.dataplane.port.DataPlaneSignalingApiController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static jakarta.ws.rs.core.MediaType.APPLICATION_FORM_URLENCODED;
import static jakarta.ws.rs.core.MediaType.APPLICATION_JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.eclipse.dataplane.MessageFactory.createPrepareMessage;

/**
 * Verifies the {@code oauth2_token_exchange} authorization profile against a broker that behaves like
 * <a href="https://github.com/eclipse-cfm/jwtlet">jwtlet</a>: tokens are signed with Ed25519, the caller is carried in
 * {@code sub} and no {@code client_id} nor {@code scope} claims are minted.
 */
public class AuthorizationOauth2TokenExchangeTest {

    private static final String ISSUER = "https://broker.test";
    private static final String DATA_PLANE_AUDIENCE = "data-plane";
    private static final String CONTROL_PLANE_AUDIENCE = "control-plane";
    private static final String CONTROL_PLANE_ID = "urn:principal:control-plane";
    private static final String DATA_PLANE_RESOURCE = "urn:principal:data-plane";
    private static final String CONTROL_PLANE_WORKLOAD_TOKEN = "control-plane-sa-token";
    private static final String DATA_PLANE_WORKLOAD_TOKEN = "data-plane-sa-token";

    private final HttpServer httpServer = new HttpServer();
    private TokenExchangeBroker broker;
    private ControlPlane controlPlane;
    private Dataplane dataPlane;

    @BeforeEach
    void setUp() throws JOSEException {
        httpServer.start();

        broker = new TokenExchangeBroker(ISSUER, Map.of(
                CONTROL_PLANE_WORKLOAD_TOKEN, CONTROL_PLANE_ID,
                DATA_PLANE_WORKLOAD_TOKEN, DATA_PLANE_RESOURCE
        ));
        httpServer.deploy("/broker", broker);

        var dataPlaneAuthorization = Oauth2TokenExchangeAuthorization.newInstance()
                .issuer(ISSUER)
                .jwksUri(brokerUrl("/jwks"))
                .audience(DATA_PLANE_AUDIENCE)
                .tokenExchangeEndpoint(brokerUrl("/token"))
                .resource(DATA_PLANE_RESOURCE)
                .exchangeAudience(CONTROL_PLANE_AUDIENCE)
                .workloadCredential(() -> DATA_PLANE_WORKLOAD_TOKEN)
                .build();

        dataPlane = Dataplane.newInstance()
                .id("data-plane")
                .registerAuthorization(dataPlaneAuthorization)
                .onPrepare(dataFlow -> {
                    dataFlow.transitionToPreparing();
                    return Result.success(dataFlow);
                })
                .build();

        var controlPlaneAuthorization = Oauth2TokenExchangeAuthorization.newInstance()
                .issuer(ISSUER)
                .jwksUri(brokerUrl("/jwks"))
                .audience(CONTROL_PLANE_AUDIENCE)
                .tokenExchangeEndpoint(brokerUrl("/token"))
                .resource(CONTROL_PLANE_ID)
                .exchangeAudience(DATA_PLANE_AUDIENCE)
                .workloadCredential(() -> CONTROL_PLANE_WORKLOAD_TOKEN)
                .build();

        controlPlane = ControlPlane.newInstance()
                .authorizationTokenGenerator(() -> controlPlaneAuthorization.authorizationHeader(tokenExchangeProfile()))
                .build();
        controlPlane.setAuthorizationValidation(requestContext -> requestContext
                .containsHeaderString("Authorization", authorization -> {
                    var callerId = controlPlaneAuthorization.extractCallerId(authorization);
                    return callerId.succeeded() && Objects.equals(callerId.getContent(), DATA_PLANE_RESOURCE);
                }));

        controlPlane.initialize(httpServer, "/data-plane", "/data-plane");
        httpServer.deploy("/data-plane", new DataPlaneSignalingApiController(dataPlane));

        dataPlane.registerControlPlane(new ControlPlaneRegistrationMessage(
                CONTROL_PLANE_ID,
                controlPlane.consumerCallbackAddress(),
                tokenExchangeProfile()
        )).orElseThrow(RuntimeException::new);
    }

    @AfterEach
    void tearDown() {
        httpServer.stop();
    }

    @Test
    void shouldCommunicateBothWaysUsingEd25519ExchangedTokens() {
        var consumerProcessId = "consumer_" + UUID.randomUUID();

        controlPlane.consumerPrepare(createPrepareMessage(consumerProcessId, "FileSystemAsync-PUSH")).statusCode(202);

        var notifyPreparedResult = dataPlane.notifyPrepared(consumerProcessId, Result::success);

        assertThat(notifyPreparedResult.succeeded()).isTrue();
        assertThat(broker.exchanges.get()).isEqualTo(2);
    }

    @Test
    void shouldExchangeTokenForEveryRequest() {
        controlPlane.consumerPrepare(createPrepareMessage("consumer_" + UUID.randomUUID(), "FileSystemAsync-PUSH")).statusCode(202);
        controlPlane.consumerPrepare(createPrepareMessage("consumer_" + UUID.randomUUID(), "FileSystemAsync-PUSH")).statusCode(202);

        assertThat(broker.exchanges.get()).isEqualTo(2);
    }

    @Test
    void shouldIdentifyCallerByClientId_whenPresent() {
        broker.extraClaims.put("client_id", CONTROL_PLANE_ID);
        broker.subjectOverride = "urn:principal:another-principal";

        controlPlane.consumerPrepare(createPrepareMessage("consumer_" + UUID.randomUUID(), "FileSystemAsync-PUSH")).statusCode(202);
    }

    @Test
    void shouldVerifyRsaSignedTokens() throws JOSEException {
        broker.useKey(new RSAKeyGenerator(2048).keyID("rsa-key").generate());

        controlPlane.consumerPrepare(createPrepareMessage("consumer_" + UUID.randomUUID(), "FileSystemAsync-PUSH")).statusCode(202);
    }

    @Test
    void shouldRejectToken_whenSignedWithUnknownKey() {
        broker.signWithUnpublishedKey = true;

        controlPlane.consumerPrepare(createPrepareMessage("consumer_" + UUID.randomUUID(), "FileSystemAsync-PUSH")).statusCode(401);
    }

    @Test
    void shouldRejectToken_whenIssuerDoesNotMatch() {
        broker.issuer = "https://another-broker.test";

        controlPlane.consumerPrepare(createPrepareMessage("consumer_" + UUID.randomUUID(), "FileSystemAsync-PUSH")).statusCode(401);
    }

    @Test
    void shouldRejectToken_whenAudienceDoesNotMatch() {
        broker.audienceOverride = "another-data-plane";

        controlPlane.consumerPrepare(createPrepareMessage("consumer_" + UUID.randomUUID(), "FileSystemAsync-PUSH")).statusCode(401);
    }

    @Test
    void shouldRejectToken_whenRequiredScopeIsNotGranted() {
        var authorization = Oauth2TokenExchangeAuthorization.newInstance()
                .issuer(ISSUER)
                .jwksUri(brokerUrl("/jwks"))
                .audience(DATA_PLANE_AUDIENCE)
                .requiredScopes("signaling:dataflow")
                .build();
        var token = broker.issueJwt(CONTROL_PLANE_ID, DATA_PLANE_AUDIENCE);

        assertThat(authorization.extractCallerId("Bearer " + token).failed()).isTrue();

        broker.extraClaims.put("scope", "signaling:dataflow other");
        var tokenWithScope = broker.issueJwt(CONTROL_PLANE_ID, DATA_PLANE_AUDIENCE);

        assertThat(authorization.extractCallerId("Bearer " + tokenWithScope).getContent()).isEqualTo(CONTROL_PLANE_ID);
    }

    @Test
    void shouldFailExchange_whenWorkloadCredentialIsNotRecognized() {
        var authorization = Oauth2TokenExchangeAuthorization.newInstance()
                .issuer(ISSUER)
                .jwksUri(brokerUrl("/jwks"))
                .audience(DATA_PLANE_AUDIENCE)
                .tokenExchangeEndpoint(brokerUrl("/token"))
                .resource(DATA_PLANE_RESOURCE)
                .workloadCredential(() -> "unknown-sa-token")
                .build();

        assertThat(authorization.authorizationHeader(tokenExchangeProfile()).failed()).isTrue();
    }

    @Test
    void shouldNotSendWorkloadCredentialToProfileEndpoint() {
        var maliciousProfile = new AuthorizationProfile(Oauth2TokenExchangeAuthorization.TYPE)
                .withAttribute("tokenExchangeEndpoint", brokerUrl("/token"));
        var withoutLocalEndpoint = Oauth2TokenExchangeAuthorization.newInstance()
                .issuer(ISSUER)
                .jwksUri(brokerUrl("/jwks"))
                .audience(DATA_PLANE_AUDIENCE)
                .resource(DATA_PLANE_RESOURCE)
                .workloadCredential(() -> DATA_PLANE_WORKLOAD_TOKEN)
                .build();
        var exchangesBefore = broker.exchanges.get();

        assertThat(withoutLocalEndpoint.authorizationHeader(maliciousProfile).failed()).isTrue();
        assertThat(broker.exchanges.get()).isEqualTo(exchangesBefore);
    }

    @Test
    void shouldAcceptOpaqueToken() {
        broker.opaqueToken = "opaque-access-token";
        var authorization = dataPlaneOutgoingAuthorization();

        assertThat(authorization.authorizationHeader(tokenExchangeProfile()).getContent()).isEqualTo("Bearer opaque-access-token");
        assertThat(authorization.authorizationHeader(tokenExchangeProfile()).getContent()).isEqualTo("Bearer opaque-access-token");
        assertThat(broker.exchanges.get()).isEqualTo(2);
    }

    private Oauth2TokenExchangeAuthorization dataPlaneOutgoingAuthorization() {
        return Oauth2TokenExchangeAuthorization.newInstance()
                .issuer(ISSUER)
                .jwksUri(brokerUrl("/jwks"))
                .audience(DATA_PLANE_AUDIENCE)
                .tokenExchangeEndpoint(brokerUrl("/token"))
                .resource(DATA_PLANE_RESOURCE)
                .exchangeAudience(CONTROL_PLANE_AUDIENCE)
                .workloadCredential(() -> DATA_PLANE_WORKLOAD_TOKEN)
                .build();
    }

    private AuthorizationProfile tokenExchangeProfile() {
        return new AuthorizationProfile(Oauth2TokenExchangeAuthorization.TYPE)
                .withAttribute("tokenExchangeEndpoint", brokerUrl("/token"))
                .withAttribute("issuer", ISSUER)
                .withAttribute("jwksUri", brokerUrl("/jwks"))
                .withAttribute("resource", CONTROL_PLANE_ID);
    }

    private String brokerUrl(String path) {
        return "http://localhost:" + httpServer.port() + "/broker" + path;
    }

    /**
     * Minimal RFC 8693 token exchange broker: maps workload credentials to principals and mints JWTs with {@code sub}
     * set to the requested resource, like jwtlet does.
     */
    @Path("/")
    public static class TokenExchangeBroker {

        private final Map<String, String> principals;
        private final Map<String, Object> extraClaims = new HashMap<>();
        private final AtomicInteger exchanges = new AtomicInteger();
        private final OctetKeyPair unpublishedKey;
        private JWK signingKey;
        private String issuer;
        private String audienceOverride;
        private String subjectOverride;
        private boolean signWithUnpublishedKey;
        private String opaqueToken;

        public TokenExchangeBroker(String issuer, Map<String, String> principals) throws JOSEException {
            this.issuer = issuer;
            this.principals = new HashMap<>(principals);
            this.signingKey = new OctetKeyPairGenerator(Curve.Ed25519).keyID("ed25519-key").generate();
            this.unpublishedKey = new OctetKeyPairGenerator(Curve.Ed25519).keyID("ed25519-key").generate();
        }

        void useKey(JWK key) {
            this.signingKey = key;
        }

        @POST
        @Path("/token")
        @Consumes(APPLICATION_FORM_URLENCODED)
        @Produces(APPLICATION_JSON)
        public Response token(
                @FormParam("grant_type") String grantType,
                @FormParam("subject_token") String subjectToken,
                @FormParam("subject_token_type") String subjectTokenType,
                @FormParam("resource") String resource,
                @FormParam("audience") String audience,
                @FormParam("client_id") String clientId
        ) {
            exchanges.incrementAndGet();

            if (!"urn:ietf:params:oauth:grant-type:token-exchange".equals(grantType)
                    || !"urn:ietf:params:oauth:token-type:jwt".equals(subjectTokenType)
                    || clientId != null
                    || audience == null) {
                return Response.status(400).entity(Map.of("error", "invalid_request")).build();
            }

            if (resource == null || !resource.equals(principals.get(subjectToken))) {
                return Response.status(401).entity(Map.of("error", "unauthorized_client")).build();
            }

            var sub = subjectOverride != null ? subjectOverride : resource;
            var token = opaqueToken != null ? opaqueToken : issueJwt(sub, audienceOverride != null ? audienceOverride : audience);
            return Response.ok(Map.of(
                    "access_token", token,
                    "issued_token_type", "urn:ietf:params:oauth:token-type:jwt",
                    "token_type", "Bearer",
                    "expires_in", 300
            )).build();
        }

        @GET
        @Path("/jwks")
        @Produces(APPLICATION_JSON)
        public Response jwks() {
            return Response.ok(new JWKSet(signingKey.toPublicJWK()).toJSONObject()).build();
        }

        String issueJwt(String sub, String audience) {
            var now = new Date();
            var claims = new JWTClaimsSet.Builder()
                    .subject(sub)
                    .issuer(issuer)
                    .audience(List.of(audience))
                    .issueTime(now)
                    .notBeforeTime(now)
                    .expirationTime(new Date(now.getTime() + 300_000))
                    .jwtID(UUID.randomUUID().toString())
                    .claim("act", Map.of("sub", "system:serviceaccount:ns:sa", "iss", "https://kubernetes.default.svc"));
            extraClaims.forEach(claims::claim);

            var key = signWithUnpublishedKey ? unpublishedKey : signingKey;
            try {
                JWSSigner signer;
                JWSAlgorithm algorithm;
                if (key instanceof OctetKeyPair okp) {
                    signer = new Ed25519Signer(okp);
                    algorithm = JWSAlgorithm.EdDSA;
                } else {
                    signer = new RSASSASigner((RSAKey) key);
                    algorithm = JWSAlgorithm.RS256;
                }
                var header = new JWSHeader.Builder(algorithm).keyID(key.getKeyID()).type(JOSEObjectType.JWT).build();
                var jwt = new SignedJWT(header, claims.build());
                jwt.sign(signer);
                return jwt.serialize();
            } catch (JOSEException e) {
                throw new RuntimeException(e);
            }
        }
    }
}
