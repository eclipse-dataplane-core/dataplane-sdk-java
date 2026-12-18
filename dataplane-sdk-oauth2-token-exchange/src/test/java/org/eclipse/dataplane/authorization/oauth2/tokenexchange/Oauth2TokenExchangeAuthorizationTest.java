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

package org.eclipse.dataplane.authorization.oauth2.tokenexchange;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.Ed25519Signer;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.OctetKeyPair;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.OctetKeyPairGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.eclipse.dataplane.domain.registration.AuthorizationProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Oauth2TokenExchangeAuthorizationTest {

    private static final String ISSUER = "https://broker.test";
    private static final String AUDIENCE = "data-plane";
    private static final String CALLER_ID = "urn:principal:control-plane";
    private static final String RESOURCE = "urn:principal:data-plane";
    private static final String EXCHANGE_AUDIENCE = "control-plane";
    private static final String WORKLOAD_TOKEN = "data-plane-sa-token";

    private final List<Map<String, String>> exchangeRequests = new CopyOnWriteArrayList<>();
    private HttpServer broker;
    private JWK publishedKey;
    private int exchangeStatus = 200;
    private String exchangeResponse = "{\"access_token\":\"exchanged-token\",\"token_type\":\"Bearer\"}";

    @BeforeEach
    void setUp() throws Exception {
        publishedKey = new OctetKeyPairGenerator(Curve.Ed25519).keyID("ed25519-key").generate();

        broker = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        broker.createContext("/jwks", exchange -> respond(exchange, 200, new JWKSet(publishedKey.toPublicJWK()).toString()));
        broker.createContext("/token", exchange -> {
            exchangeRequests.add(parseForm(exchange));
            respond(exchange, exchangeStatus, exchangeResponse);
        });
        broker.start();
    }

    @AfterEach
    void tearDown() {
        broker.stop(0);
    }

    @Test
    void shouldRequireVerificationParameters() {
        assertThatThrownBy(() -> Oauth2TokenExchangeAuthorization.newInstance().jwksUri(url("/jwks")).audience(AUDIENCE).build())
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> Oauth2TokenExchangeAuthorization.newInstance().issuer(ISSUER).audience(AUDIENCE).build())
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> Oauth2TokenExchangeAuthorization.newInstance().issuer(ISSUER).jwksUri(url("/jwks")).build())
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void shouldRejectInvalidJwksUri() {
        assertThatThrownBy(() -> Oauth2TokenExchangeAuthorization.newInstance().issuer(ISSUER).audience(AUDIENCE).jwksUri("not-a-url").build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldHaveTokenExchangeType() {
        assertThat(verifyingAuthorization().build().type()).isEqualTo("oauth2_token_exchange");
    }

    @Nested
    class AuthorizationHeader {

        @Test
        void shouldExchangeWorkloadCredentialAtLocalEndpoint() {
            var authorization = exchangingAuthorization().scope("signaling:dataflow").build();

            var result = authorization.authorizationHeader(counterpartProfile());

            assertThat(result.succeeded()).isTrue();
            assertThat(result.getContent()).isEqualTo("Bearer exchanged-token");
            assertThat(exchangeRequests).singleElement().isEqualTo(Map.of(
                    "grant_type", "urn:ietf:params:oauth:grant-type:token-exchange",
                    "subject_token", WORKLOAD_TOKEN,
                    "subject_token_type", "urn:ietf:params:oauth:token-type:jwt",
                    "resource", RESOURCE,
                    "requested_token_type", "urn:ietf:params:oauth:token-type:jwt",
                    "audience", EXCHANGE_AUDIENCE,
                    "scope", "signaling:dataflow"
            ));
        }

        @Test
        void shouldNotSendOptionalParameters_whenNotConfigured() {
            var authorization = verifyingAuthorization()
                    .tokenExchangeEndpoint(url("/token"))
                    .resource(RESOURCE)
                    .workloadCredential(() -> WORKLOAD_TOKEN)
                    .build();

            assertThat(authorization.authorizationHeader(counterpartProfile()).succeeded()).isTrue();
            assertThat(exchangeRequests).singleElement().satisfies(form -> assertThat(form).doesNotContainKeys("audience", "scope"));
        }

        @Test
        void shouldExchangeTokenForEveryRequest() {
            var authorization = exchangingAuthorization().build();

            authorization.authorizationHeader(counterpartProfile());
            authorization.authorizationHeader(counterpartProfile());

            assertThat(exchangeRequests).hasSize(2);
        }

        @Test
        void shouldReadWorkloadCredentialFromFile(@TempDir Path directory) throws IOException {
            var file = Files.writeString(directory.resolve("token"), "  file-sa-token\n");
            var authorization = exchangingAuthorization().workloadCredentialFile(file).build();

            assertThat(authorization.authorizationHeader(counterpartProfile()).succeeded()).isTrue();
            assertThat(exchangeRequests).singleElement().satisfies(form -> assertThat(form).containsEntry("subject_token", "file-sa-token"));
        }

        @Test
        void shouldFail_whenWorkloadCredentialFileIsMissing(@TempDir Path directory) {
            var authorization = exchangingAuthorization().workloadCredentialFile(directory.resolve("missing")).build();

            assertThat(authorization.authorizationHeader(counterpartProfile()).failed()).isTrue();
            assertThat(exchangeRequests).isEmpty();
        }

        @Test
        void shouldNotSendWorkloadCredentialToProfileEndpoint() {
            var withoutLocalEndpoint = verifyingAuthorization()
                    .resource(RESOURCE)
                    .workloadCredential(() -> WORKLOAD_TOKEN)
                    .build();

            assertThat(withoutLocalEndpoint.authorizationHeader(counterpartProfile()).failed()).isTrue();
            assertThat(exchangeRequests).isEmpty();
        }

        @Test
        void shouldFail_whenBrokerRejectsExchange() {
            exchangeStatus = 401;
            exchangeResponse = "{\"error\":\"unauthorized_client\"}";

            assertThat(exchangingAuthorization().build().authorizationHeader(counterpartProfile()).failed()).isTrue();
        }

        @Test
        void shouldFail_whenResponseContainsNoAccessToken() {
            exchangeResponse = "{\"token_type\":\"Bearer\"}";

            assertThat(exchangingAuthorization().build().authorizationHeader(counterpartProfile()).failed()).isTrue();
        }

        @Test
        void shouldAcceptOpaqueToken() {
            exchangeResponse = "{\"access_token\":\"opaque-access-token\"}";

            var result = exchangingAuthorization().build().authorizationHeader(counterpartProfile());

            assertThat(result.getContent()).isEqualTo("Bearer opaque-access-token");
        }

        private Oauth2TokenExchangeAuthorization.Builder exchangingAuthorization() {
            return verifyingAuthorization()
                    .tokenExchangeEndpoint(url("/token"))
                    .resource(RESOURCE)
                    .exchangeAudience(EXCHANGE_AUDIENCE)
                    .workloadCredential(() -> WORKLOAD_TOKEN);
        }

        private AuthorizationProfile counterpartProfile() {
            return new AuthorizationProfile(Oauth2TokenExchangeAuthorization.TYPE)
                    .withAttribute("tokenExchangeEndpoint", url("/token"))
                    .withAttribute("resource", "urn:principal:control-plane");
        }
    }

    @Nested
    class ExtractCallerId {

        @Test
        void shouldReturnSubject_whenEd25519TokenIsValid() {
            var result = verifyingAuthorization().build().extractCallerId(bearer(publishedKey, claims -> { }));

            assertThat(result.succeeded()).isTrue();
            assertThat(result.getContent()).isEqualTo(CALLER_ID);
        }

        @Test
        void shouldVerifyRsaSignedToken() throws JOSEException {
            publishedKey = new RSAKeyGenerator(2048).keyID("rsa-key").generate();

            assertThat(verifyingAuthorization().build().extractCallerId(bearer(publishedKey, claims -> { })).getContent()).isEqualTo(CALLER_ID);
        }

        @Test
        void shouldVerifyEcSignedToken() throws JOSEException {
            publishedKey = new ECKeyGenerator(Curve.P_256).keyID("ec-key").generate();

            assertThat(verifyingAuthorization().build().extractCallerId(bearer(publishedKey, claims -> { })).getContent()).isEqualTo(CALLER_ID);
        }

        @Test
        void shouldIdentifyCallerByClientId_whenPresent() {
            var header = bearer(publishedKey, claims -> claims.subject("urn:principal:another-principal").claim("client_id", CALLER_ID));

            assertThat(verifyingAuthorization().build().extractCallerId(header).getContent()).isEqualTo(CALLER_ID);
        }

        @Test
        void shouldFallBackToSubject_whenClientIdIsBlank() {
            var header = bearer(publishedKey, claims -> claims.claim("client_id", " "));

            assertThat(verifyingAuthorization().build().extractCallerId(header).getContent()).isEqualTo(CALLER_ID);
        }

        @Test
        void shouldAcceptAccessTokenType() {
            var header = bearer(publishedKey, new JOSEObjectType("at+jwt"), claims -> { });

            assertThat(verifyingAuthorization().build().extractCallerId(header).succeeded()).isTrue();
        }

        @Test
        void shouldAcceptCaseInsensitiveBearerScheme() {
            var header = bearer(publishedKey, claims -> { }).replace("Bearer ", "bearer ");

            assertThat(verifyingAuthorization().build().extractCallerId(header).succeeded()).isTrue();
        }

        @Test
        void shouldReject_whenTokenTypeIsNotAccepted() {
            var header = bearer(publishedKey, new JOSEObjectType("dpop+jwt"), claims -> { });

            assertThat(verifyingAuthorization().build().extractCallerId(header).failed()).isTrue();
        }

        @Test
        void shouldReject_whenSignedWithUnpublishedKey() throws JOSEException {
            var unpublishedKey = new OctetKeyPairGenerator(Curve.Ed25519).keyID(publishedKey.getKeyID()).generate();

            assertThat(verifyingAuthorization().build().extractCallerId(bearer(unpublishedKey, claims -> { })).failed()).isTrue();
        }

        @Test
        void shouldReject_whenIssuerDoesNotMatch() {
            var header = bearer(publishedKey, claims -> claims.issuer("https://another-broker.test"));

            assertThat(verifyingAuthorization().build().extractCallerId(header).failed()).isTrue();
        }

        @Test
        void shouldReject_whenAudienceDoesNotMatch() {
            var header = bearer(publishedKey, claims -> claims.audience("another-data-plane"));

            assertThat(verifyingAuthorization().build().extractCallerId(header).failed()).isTrue();
        }

        @Test
        void shouldReject_whenRequiredClaimIsMissing() {
            var header = bearer(publishedKey, claims -> claims.issueTime(null));

            assertThat(verifyingAuthorization().build().extractCallerId(header).failed()).isTrue();
        }

        @Test
        void shouldReject_whenTokenIsExpired() {
            var past = new Date(System.currentTimeMillis() - 600_000);
            var header = bearer(publishedKey, claims -> claims.issueTime(past).notBeforeTime(past).expirationTime(past));

            assertThat(verifyingAuthorization().build().extractCallerId(header).failed()).isTrue();
        }

        @Test
        void shouldReject_whenRequiredScopeIsNotGranted() {
            var authorization = verifyingAuthorization().requiredScopes("signaling:dataflow").build();

            assertThat(authorization.extractCallerId(bearer(publishedKey, claims -> { })).failed()).isTrue();
            assertThat(authorization.extractCallerId(bearer(publishedKey, claims -> claims.claim("scope", "other"))).failed()).isTrue();
        }

        @Test
        void shouldAccept_whenRequiredScopeIsGranted() {
            var authorization = verifyingAuthorization().requiredScopes("signaling:dataflow").build();

            assertThat(authorization.extractCallerId(bearer(publishedKey, claims -> claims.claim("scope", "signaling:dataflow other"))).succeeded()).isTrue();
            assertThat(authorization.extractCallerId(bearer(publishedKey, claims -> claims.claim("scope", List.of("other", "signaling:dataflow")))).succeeded()).isTrue();
        }

        @Test
        void shouldReject_whenHeaderIsNotBearer() {
            var authorization = verifyingAuthorization().build();

            assertThat(authorization.extractCallerId(null).failed()).isTrue();
            assertThat(authorization.extractCallerId("Basic dXNlcjpwYXNz").failed()).isTrue();
        }

        @Test
        void shouldReject_whenTokenIsNotJwt() {
            assertThat(verifyingAuthorization().build().extractCallerId("Bearer opaque-access-token").failed()).isTrue();
        }

        private String bearer(JWK key, Consumer<JWTClaimsSet.Builder> customizer) {
            return bearer(key, JOSEObjectType.JWT, customizer);
        }

        private String bearer(JWK key, JOSEObjectType type, Consumer<JWTClaimsSet.Builder> customizer) {
            var now = new Date();
            var claims = new JWTClaimsSet.Builder()
                    .subject(CALLER_ID)
                    .issuer(ISSUER)
                    .audience(List.of(AUDIENCE))
                    .issueTime(now)
                    .notBeforeTime(now)
                    .expirationTime(new Date(now.getTime() + 300_000))
                    .jwtID(UUID.randomUUID().toString());
            customizer.accept(claims);

            try {
                JWSSigner signer;
                JWSAlgorithm algorithm;
                if (key instanceof OctetKeyPair okp) {
                    signer = new Ed25519Signer(okp);
                    algorithm = JWSAlgorithm.EdDSA;
                } else if (key instanceof ECKey ecKey) {
                    signer = new ECDSASigner(ecKey);
                    algorithm = JWSAlgorithm.ES256;
                } else {
                    signer = new RSASSASigner((RSAKey) key);
                    algorithm = JWSAlgorithm.RS256;
                }
                var header = new JWSHeader.Builder(algorithm).keyID(key.getKeyID()).type(type).build();
                var jwt = new SignedJWT(header, claims.build());
                jwt.sign(signer);
                return "Bearer " + jwt.serialize();
            } catch (JOSEException e) {
                throw new RuntimeException(e);
            }
        }
    }

    private Oauth2TokenExchangeAuthorization.Builder verifyingAuthorization() {
        return Oauth2TokenExchangeAuthorization.newInstance()
                .issuer(ISSUER)
                .jwksUri(url("/jwks"))
                .audience(AUDIENCE);
    }

    private String url(String path) {
        return "http://localhost:" + broker.getAddress().getPort() + path;
    }

    private static Map<String, String> parseForm(HttpExchange exchange) throws IOException {
        var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        return Arrays.stream(body.split("&"))
                .map(pair -> pair.split("=", 2))
                .collect(Collectors.toMap(
                        pair -> URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                        pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)
                ));
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
