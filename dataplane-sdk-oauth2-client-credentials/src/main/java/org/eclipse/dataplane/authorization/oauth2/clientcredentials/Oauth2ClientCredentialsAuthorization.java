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

import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import org.eclipse.dataplane.domain.Result;
import org.eclipse.dataplane.domain.registration.Authorization;
import org.eclipse.dataplane.domain.registration.AuthorizationProfile;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.nimbusds.jose.proc.JWSAlgorithmFamilyJWSKeySelector.fromJWKSource;

/**
 * OAuth2 client credentials {@link Authorization} implementation.
 * Incoming tokens are verified against the keys exposed at the configured JWKS endpoint, and their {@code iss} and
 * {@code aud} claims must match the expected issuer and audience.
 */
public class Oauth2ClientCredentialsAuthorization implements Authorization {

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String jwksUri;
    private final String issuer;
    private final String audience;

    /**
     * Create a new OAuth2 client credentials authorization.
     *
     * @param jwksUri the uri of the JWKS endpoint used to verify incoming token signatures.
     * @param issuer the expected value of the {@code iss} claim of incoming tokens.
     * @param audience the expected value contained in the {@code aud} claim of incoming tokens.
     */
    public Oauth2ClientCredentialsAuthorization(String jwksUri, String issuer, String audience) {
        this.jwksUri = Objects.requireNonNull(jwksUri, "jwksUri is required for JWT verification");
        this.issuer = Objects.requireNonNull(issuer, "issuer is required for JWT verification");
        this.audience = Objects.requireNonNull(audience, "audience is required for JWT verification");
    }

    @Override
    public String type() {
        return "oauth2_client_credentials";
    }

    @Override
    public Result<String> authorizationHeader(AuthorizationProfile profile) {
        var tokenEndpoint = profile.stringAttribute("tokenEndpoint");

        var parameters = Map.of(
                "grant_type", "client_credentials",
                "client_id", profile.stringAttribute("clientId"),
                "client_secret", profile.stringAttribute("clientSecret")
        );

        var form = parameters.entrySet()
                .stream()
                .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));

        var request = HttpRequest.newBuilder(URI.create(tokenEndpoint))
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .build();

        try {
            var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            var body = response.body();
            var accessToken = objectMapper.readValue(body, Map.class).get("access_token").toString();
            return Result.success("Bearer " + accessToken);
        } catch (Exception e) {
            return Result.failure(e);
        }

    }

    @Override
    public Result<String> extractCallerId(String authorizationHeader) {
        try {
            var token = authorizationHeader.substring("Bearer ".length());

            var jwtProcessor = new DefaultJWTProcessor<>();
            jwtProcessor.setJWSKeySelector(fromJWKSource(JWKSourceBuilder.create(URI.create(jwksUri).toURL()).build()));
            jwtProcessor.setJWTClaimsSetVerifier(new DefaultJWTClaimsVerifier<>(
                    Set.of(audience),
                    new JWTClaimsSet.Builder().issuer(issuer).build(),
                    Set.of(),
                    null
            ));

            var claimsSet = jwtProcessor.process(token, null);
            var sub = claimsSet.getSubject();
            if (sub == null) {
                return Result.failure(new RuntimeException("JWT missing sub claim"));
            }
            return Result.success(sub);
        } catch (Exception e) {
            return Result.failure(e);
        }
    }
}
