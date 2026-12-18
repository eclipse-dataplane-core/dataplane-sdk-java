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

package org.eclipse.dataplane.authorization.oauth2.clientcredentials;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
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

class Oauth2ClientCredentialsAuthorizationTest {

    private static final String ISSUER = "https://issuer.test";
    private static final String AUDIENCE = "data-plane";
    private static final String CLIENT_ID = "control-plane";
    private static final String CLIENT_SECRET = "control-plane-secret";

    private final List<Map<String, String>> tokenRequests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private RSAKey publishedKey;
    private int tokenStatus = 200;
    private String tokenResponse = "{\"access_token\":\"issued-token\"}";
    private Oauth2ClientCredentialsAuthorization authorization;

    @BeforeEach
    void setUp() throws Exception {
        publishedKey = new RSAKeyGenerator(2048).keyID("key-1").generate();

        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/jwks", exchange -> respond(exchange, 200, new JWKSet(publishedKey.toPublicJWK()).toString()));
        server.createContext("/token", exchange -> {
            tokenRequests.add(parseForm(exchange));
            respond(exchange, tokenStatus, tokenResponse);
        });
        server.start();

        authorization = new Oauth2ClientCredentialsAuthorization(url("/jwks"), ISSUER, AUDIENCE);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void shouldRequireVerificationParameters() {
        assertThatThrownBy(() -> new Oauth2ClientCredentialsAuthorization(null, ISSUER, AUDIENCE)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Oauth2ClientCredentialsAuthorization(url("/jwks"), null, AUDIENCE)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Oauth2ClientCredentialsAuthorization(url("/jwks"), ISSUER, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void shouldHaveClientCredentialsType() {
        assertThat(authorization.type()).isEqualTo("oauth2_client_credentials");
    }

    @Nested
    class AuthorizationHeader {

        @Test
        void shouldObtainTokenFromProfileTokenEndpoint() {
            var result = authorization.authorizationHeader(profile());

            assertThat(result.succeeded()).isTrue();
            assertThat(result.getContent()).isEqualTo("Bearer issued-token");
            assertThat(tokenRequests).singleElement().isEqualTo(Map.of(
                    "grant_type", "client_credentials",
                    "client_id", CLIENT_ID,
                    "client_secret", CLIENT_SECRET
            ));
        }

        @Test
        void shouldFail_whenTokenEndpointDoesNotReturnAccessToken() {
            tokenStatus = 401;
            tokenResponse = "{\"error\":\"invalid_client\"}";

            assertThat(authorization.authorizationHeader(profile()).failed()).isTrue();
        }

        @Test
        void shouldFail_whenTokenEndpointIsNotReachable() {
            server.stop(0);

            assertThat(authorization.authorizationHeader(profile()).failed()).isTrue();
        }

        private AuthorizationProfile profile() {
            return new AuthorizationProfile("oauth2_client_credentials")
                    .withAttribute("tokenEndpoint", url("/token"))
                    .withAttribute("clientId", CLIENT_ID)
                    .withAttribute("clientSecret", CLIENT_SECRET);
        }
    }

    @Nested
    class ExtractCallerId {

        @Test
        void shouldReturnSubject_whenTokenIsValid() {
            var result = authorization.extractCallerId("Bearer " + token(publishedKey, claims -> { }));

            assertThat(result.succeeded()).isTrue();
            assertThat(result.getContent()).isEqualTo(CLIENT_ID);
        }

        @Test
        void shouldReject_whenIssuerDoesNotMatch() {
            var token = token(publishedKey, claims -> claims.issuer("https://another-issuer.test"));

            assertThat(authorization.extractCallerId("Bearer " + token).failed()).isTrue();
        }

        @Test
        void shouldReject_whenAudienceDoesNotMatch() {
            var token = token(publishedKey, claims -> claims.audience("another-data-plane"));

            assertThat(authorization.extractCallerId("Bearer " + token).failed()).isTrue();
        }

        @Test
        void shouldReject_whenAudienceIsMissing() {
            var token = token(publishedKey, claims -> claims.audience((String) null));

            assertThat(authorization.extractCallerId("Bearer " + token).failed()).isTrue();
        }

        @Test
        void shouldReject_whenSubjectIsMissing() {
            var token = token(publishedKey, claims -> claims.subject(null));

            assertThat(authorization.extractCallerId("Bearer " + token).failed()).isTrue();
        }

        @Test
        void shouldReject_whenTokenIsExpired() {
            var past = new Date(System.currentTimeMillis() - 600_000);
            var token = token(publishedKey, claims -> claims.issueTime(past).notBeforeTime(past).expirationTime(past));

            assertThat(authorization.extractCallerId("Bearer " + token).failed()).isTrue();
        }

        @Test
        void shouldReject_whenSignedWithUnpublishedKey() throws JOSEException {
            var unpublishedKey = new RSAKeyGenerator(2048).keyID(publishedKey.getKeyID()).generate();

            assertThat(authorization.extractCallerId("Bearer " + token(unpublishedKey, claims -> { })).failed()).isTrue();
        }

        @Test
        void shouldReject_whenTokenIsNotJwt() {
            assertThat(authorization.extractCallerId("Bearer not-a-jwt").failed()).isTrue();
        }
    }

    private String token(RSAKey key, Consumer<JWTClaimsSet.Builder> customizer) {
        var now = new Date();
        var claims = new JWTClaimsSet.Builder()
                .subject(CLIENT_ID)
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .issueTime(now)
                .notBeforeTime(now)
                .expirationTime(new Date(now.getTime() + 60_000))
                .jwtID(UUID.randomUUID().toString());
        customizer.accept(claims);

        var header = new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).type(JOSEObjectType.JWT).build();
        var jwt = new SignedJWT(header, claims.build());
        try {
            jwt.sign(new RSASSASigner(key));
        } catch (JOSEException e) {
            throw new RuntimeException(e);
        }
        return jwt.serialize();
    }

    private String url(String path) {
        return "http://localhost:" + server.getAddress().getPort() + path;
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
