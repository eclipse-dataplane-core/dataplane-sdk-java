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
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.Ed25519Verifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.OctetKeyPair;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.BadJOSEException;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import org.eclipse.dataplane.domain.Result;
import org.eclipse.dataplane.domain.registration.Authorization;
import org.eclipse.dataplane.domain.registration.AuthorizationProfile;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * OAuth 2 Token Exchange ({@code oauth2_token_exchange}) {@link Authorization} implementation, as defined by the
 * <a href="https://eclipse-dataplane-signaling.github.io/profiles/HEAD/#oauth-2-token-exchange">Data Plane Signaling
 * authorization profiles</a> and <a href="https://datatracker.ietf.org/doc/html/rfc8693">RFC 8693</a>.
 * <p>
 * Incoming tokens are minted by a token exchange broker: their signature is verified against the keys exposed at the
 * broker's JWKS endpoint (RSA, EC and Ed25519 keys are supported), their {@code iss} must match the broker issuer and
 * their {@code aud} must contain the audience of this party. The caller is identified by the {@code client_id} claim,
 * falling back to {@code sub}.
 * <p>
 * Outgoing tokens are obtained by exchanging a workload credential (e.g. a projected Kubernetes ServiceAccount token)
 * at the broker's token exchange endpoint. Exchanged tokens are not cached: every request triggers a fresh exchange,
 * because receivers may apply replay detection on the {@code jti} claim and reject a token presented more than once.
 */
public class Oauth2TokenExchangeAuthorization implements Authorization {

    public static final String TYPE = "oauth2_token_exchange";

    private static final String TOKEN_EXCHANGE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:token-exchange";
    private static final String JWT_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:jwt";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final Set<JOSEObjectType> ACCEPTED_TOKEN_TYPES = Set.of(JOSEObjectType.JWT, new JOSEObjectType("at+jwt"));

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final ObjectMapper objectMapper = new ObjectMapper();

    private String issuer;
    private String audience;
    private JWKSource<SecurityContext> jwkSource;
    private Set<String> requiredScopes = Set.of();
    private DefaultJWTClaimsVerifier<SecurityContext> claimsVerifier;

    private String tokenExchangeEndpoint;
    private String resource;
    private String exchangeAudience;
    private String scope;
    private Supplier<String> workloadCredential;

    private Oauth2TokenExchangeAuthorization() {
    }

    public static Builder newInstance() {
        return new Builder();
    }

    @Override
    public String type() {
        return TYPE;
    }

    /**
     * Exchange the workload credential for a JWT at the broker's token exchange endpoint configured on this instance.
     * The {@code tokenExchangeEndpoint} attribute of the passed profile is deliberately ignored: the profile is supplied
     * by the counterpart, and trusting it would let any registering party receive this party's workload credential.
     *
     * @param profile the authorization profile of the counterpart.
     * @return the "Bearer" authorization header value.
     */
    @Override
    public Result<String> authorizationHeader(AuthorizationProfile profile) {
        if (tokenExchangeEndpoint == null || resource == null || workloadCredential == null) {
            return Result.failure(new IllegalStateException("tokenExchangeEndpoint, resource and workloadCredential are required to perform token exchange"));
        }

        return exchange(tokenExchangeEndpoint).map(token -> BEARER_PREFIX + token);
    }

    @Override
    public Result<String> extractCallerId(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return Result.failure(new BadJOSEException("Authorization header is not a Bearer token"));
        }

        return Result.attempt(() -> verify(authorizationHeader.substring(BEARER_PREFIX.length()).trim()));
    }

    private String verify(String token) throws Exception {
        var jwt = SignedJWT.parse(token);
        var header = jwt.getHeader();

        if (header.getType() != null && !ACCEPTED_TOKEN_TYPES.contains(header.getType())) {
            throw new BadJOSEException("JWT typ %s not accepted".formatted(header.getType()));
        }

        var matcher = new JWKMatcher.Builder().keyUses(KeyUse.SIGNATURE, null);
        if (header.getKeyID() != null) {
            matcher.keyID(header.getKeyID());
        }
        var candidates = jwkSource.get(new JWKSelector(matcher.build()), null);

        var verified = false;
        for (var jwk : candidates) {
            var verifier = verifierFor(jwk);
            if (verifier != null && verifier.supportedJWSAlgorithms().contains(header.getAlgorithm()) && jwt.verify(verifier)) {
                verified = true;
                break;
            }
        }
        if (!verified) {
            throw new BadJOSEException("JWT signature verification failed");
        }

        var claims = jwt.getJWTClaimsSet();
        claimsVerifier.verify(claims, null);
        verifyScopes(claims);

        if (claims.getClaim("client_id") instanceof String clientId && !clientId.isBlank()) {
            return clientId;
        }
        return claims.getSubject();
    }

    private JWSVerifier verifierFor(JWK jwk) throws JOSEException {
        if (jwk instanceof RSAKey rsaKey) {
            return new RSASSAVerifier(rsaKey);
        }
        if (jwk instanceof ECKey ecKey) {
            return new ECDSAVerifier(ecKey);
        }
        if (jwk instanceof OctetKeyPair okp && Curve.Ed25519.equals(okp.getCurve())) {
            return new Ed25519Verifier(okp.toPublicJWK());
        }
        return null;
    }

    private void verifyScopes(JWTClaimsSet claims) throws BadJOSEException {
        if (requiredScopes.isEmpty()) {
            return;
        }

        var scopeClaim = claims.getClaim("scope");
        Set<String> granted;
        if (scopeClaim instanceof String scopes) {
            granted = Set.of(scopes.trim().split("\\s+"));
        } else if (scopeClaim instanceof Collection<?> scopes) {
            granted = scopes.stream().map(Object::toString).collect(Collectors.toSet());
        } else {
            granted = Set.of();
        }

        if (!granted.containsAll(requiredScopes)) {
            throw new BadJOSEException("JWT does not grant the required scopes %s".formatted(requiredScopes));
        }
    }

    private Result<String> exchange(String endpoint) {
        return Result.attempt(() -> {
            var parameters = new LinkedHashMap<String, String>();
            parameters.put("grant_type", TOKEN_EXCHANGE_GRANT_TYPE);
            parameters.put("subject_token", Objects.requireNonNull(workloadCredential.get(), "workload credential is null"));
            parameters.put("subject_token_type", JWT_TOKEN_TYPE);
            parameters.put("resource", resource);
            parameters.put("requested_token_type", JWT_TOKEN_TYPE);
            if (exchangeAudience != null) {
                parameters.put("audience", exchangeAudience);
            }
            if (scope != null) {
                parameters.put("scope", scope);
            }

            var form = parameters.entrySet().stream()
                    .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                    .collect(Collectors.joining("&"));

            var request = HttpRequest.newBuilder(URI.create(endpoint))
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .build();

            var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("Token exchange failed with status %d: %s".formatted(response.statusCode(), response.body()));
            }

            var body = objectMapper.readValue(response.body(), Map.class);
            if (!(body.get("access_token") instanceof String token)) {
                throw new IllegalStateException("Token exchange response does not contain an access_token");
            }

            return token;
        });
    }

    public static class Builder {

        private final Oauth2TokenExchangeAuthorization authorization = new Oauth2TokenExchangeAuthorization();
        private String jwksUri;

        private Builder() {
        }

        /**
         * The expected {@code iss} claim of incoming tokens, i.e. the broker issuer. Required.
         */
        public Builder issuer(String issuer) {
            authorization.issuer = issuer;
            return this;
        }

        /**
         * The URL of the broker's JWKS endpoint, used to verify incoming token signatures. Required.
         */
        public Builder jwksUri(String jwksUri) {
            this.jwksUri = jwksUri;
            return this;
        }

        /**
         * The audience that must be contained in the {@code aud} claim of incoming tokens. Required.
         * <p>
         * The profile expects this to be the identifier of this party, but brokers and counterparts may use a single
         * broker-wide audience instead (e.g. EDC requests {@code edcv} by default): in that case this must be set to
         * that value.
         */
        public Builder audience(String audience) {
            authorization.audience = audience;
            return this;
        }

        /**
         * Scopes that must be granted by the {@code scope} claim of incoming tokens. When none is set, the
         * {@code scope} claim is not checked.
         */
        public Builder requiredScopes(String... requiredScopes) {
            authorization.requiredScopes = Set.copyOf(Arrays.asList(requiredScopes));
            return this;
        }

        /**
         * The broker's token exchange endpoint used to obtain outgoing tokens. Required to obtain outgoing tokens: the
         * {@code tokenExchangeEndpoint} of the counterpart's authorization profile is never used, as it is not trusted.
         */
        public Builder tokenExchangeEndpoint(String tokenExchangeEndpoint) {
            authorization.tokenExchangeEndpoint = tokenExchangeEndpoint;
            return this;
        }

        /**
         * The Principal Resource URI that outgoing tokens speak for, sent as {@code resource} parameter.
         */
        public Builder resource(String resource) {
            authorization.resource = resource;
            return this;
        }

        /**
         * The audience requested for outgoing tokens, sent as {@code audience} parameter: the identifier of the
         * counterpart, or the broker-wide audience the counterpart expects. When not set, the parameter is not sent and
         * the broker applies its default audience.
         */
        public Builder exchangeAudience(String exchangeAudience) {
            authorization.exchangeAudience = exchangeAudience;
            return this;
        }

        /**
         * The space-separated scopes requested for outgoing tokens, sent as {@code scope} parameter. Counterparts may
         * require the {@code scope} claim (e.g. EDC does), so this should be set unless the broker grants it anyway.
         */
        public Builder scope(String scope) {
            authorization.scope = scope;
            return this;
        }

        /**
         * Supplier of the workload credential presented as {@code subject_token}, called before every exchange.
         */
        public Builder workloadCredential(Supplier<String> workloadCredential) {
            authorization.workloadCredential = workloadCredential;
            return this;
        }

        /**
         * Read the workload credential from a file (e.g. a projected Kubernetes ServiceAccount token) before every
         * exchange.
         */
        public Builder workloadCredentialFile(Path path) {
            return workloadCredential(() -> {
                try {
                    return Files.readString(path).trim();
                } catch (IOException e) {
                    throw new IllegalStateException("Cannot read workload credential from " + path, e);
                }
            });
        }

        public Oauth2TokenExchangeAuthorization build() {
            Objects.requireNonNull(authorization.issuer, "issuer is required for JWT verification");
            Objects.requireNonNull(authorization.audience, "audience is required for JWT verification");
            Objects.requireNonNull(jwksUri, "jwksUri is required for JWT verification");

            try {
                authorization.jwkSource = JWKSourceBuilder.<SecurityContext>create(URI.create(jwksUri).toURL()).build();
            } catch (MalformedURLException e) {
                throw new IllegalArgumentException("Invalid jwksUri " + jwksUri, e);
            }

            authorization.claimsVerifier = new DefaultJWTClaimsVerifier<>(
                    Set.of(authorization.audience),
                    new JWTClaimsSet.Builder().issuer(authorization.issuer).build(),
                    Set.of("sub", "exp", "iat"),
                    null
            );

            return authorization;
        }
    }
}
