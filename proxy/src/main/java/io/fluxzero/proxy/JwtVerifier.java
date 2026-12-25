/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package io.fluxzero.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.fluxzero.sdk.Fluxzero;
import lombok.SneakyThrows;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

/**
 * JwtVerifier provides functionality to verify the cryptographic signature of a JSON Web Token (JWT) and validate its
 * claims.
 * <p>
 * This class relies on a JWKS (JSON Web Key Set) endpoint to resolve public keys used to verify the JWT signature. It
 * supports the RS256 algorithm for signature verification.
 * <p>
 * The public keys are cached after being fetched from the JWKS endpoint to reduce network calls. They are refreshed
 * after 15 minutes, or earlier when a token refers to an unknown key, but never more than once per minute. A fetch that
 * takes longer than 10 seconds fails.
 * <p>
 * Cached keys remain usable while a refresh is running or after it failed, so an unavailable JWKS endpoint does not
 * cause tokens with a known key to be rejected. This is limited to 24 hours after the last successful fetch: from then
 * on tokens are refused until the keys can be fetched again. A key that has been removed from the JWKS is no longer
 * accepted after the first successful refresh.
 * <p>
 * Without any usable keys, for example while they are fetched for the first time or after that failed, nothing can be
 * said about a token. Verification then fails with a {@link KeysUnavailableException} instead of a
 * {@link SecurityException}.
 */
@Slf4j
public final class JwtVerifier {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration MAX_KEY_AGE = Duration.ofHours(24);

    private final String jwksUrl;
    private final Clock clock;
    private final Duration fetchTimeout;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    private final Duration keyRefreshFrequency = Duration.ofMinutes(15);
    private final ReentrantLock refreshLock = new ReentrantLock();
    private volatile CachedKeys keyCache = new CachedKeys(Map.of(), Instant.EPOCH);
    private volatile Instant nextScheduledRefresh = Instant.EPOCH;
    private volatile Instant nextAllowedFetch = Instant.EPOCH;

    /**
     * Creates a verifier using the system clock to validate token timestamps.
     *
     * @param jwksUrl the endpoint providing trusted public keys
     */
    public JwtVerifier(String jwksUrl) {
        this(jwksUrl, Clock.systemUTC());
    }

    JwtVerifier(String jwksUrl, Clock clock) {
        this(jwksUrl, clock, FETCH_TIMEOUT);
    }

    JwtVerifier(String jwksUrl, Clock clock, Duration fetchTimeout) {
        this.jwksUrl = jwksUrl;
        this.clock = Objects.requireNonNull(clock);
        this.fetchTimeout = Objects.requireNonNull(fetchTimeout);
    }

    /**
     * Verifies the provided JWT (JSON Web Token) for its signature, expiration, and not-before validity.
     * <p>
     * This method checks the JWT's structure and signature to ensure it has not been tampered with. It also validates
     * the optional "exp" (expiration time) and "nbf" (not-before time) claims to confirm the token is within its valid
     * usage time frame.
     *
     * @param jwt the JSON Web Token to be verified
     * @return a {@link JwtClaims} object containing the claims from the valid JWT
     */
    public JwtClaims verify(String jwt) {
        JsonNode payload = verifySignature(jwt);

        long now = clock.instant().getEpochSecond();
        if (payload.has("exp") && payload.get("exp").asLong() < now) {
            throw new SecurityException("JWT expired");
        }
        if (payload.has("nbf") && payload.get("nbf").asLong() > now) {
            throw new SecurityException("JWT not yet valid");
        }

        return new JwtClaims(payload);
    }

    @SneakyThrows
    private JsonNode verifySignature(String jwt) {
        String[] parts = jwt.split("\\.");
        if (parts.length != 3) {
            throw new SecurityException("Invalid JWT format");
        }

        String hB64 = parts[0];
        String pB64 = parts[1];
        String sB64 = parts[2];

        // Decode header + payload
        JsonNode header = mapper.readTree(base64UrlDecode(hB64));
        JsonNode payload = mapper.readTree(base64UrlDecode(pB64));

        String alg = header.get("alg").asText();
        if (!"RS256".equals(alg)) {
            throw new SecurityException("Unsupported alg: " + alg);
        }
        String kid = header.get("kid").asText();

        PublicKey key = resolveKey(kid);
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initVerify(key);
        sig.update((hB64 + "." + pB64).getBytes(StandardCharsets.UTF_8));

        if (!sig.verify(base64UrlDecode(sB64))) {
            throw new SecurityException("JWT signature invalid");
        }
        return payload;
    }

    /**
     * Resolves a public key by key identifier from the cached JWKS, refreshing stale keys and forcing another
     * refresh on a miss. Throws {@link SecurityException} if the identifier remains unknown, or
     * {@link KeysUnavailableException} if there are no usable keys to compare it with.
     * <p>
     * A cached key is returned without waiting for a refresh that is already running, and also if refreshing stale keys
     * fails, provided that the last successful fetch was less than 24 hours ago. Otherwise, retrieval failures
     * propagate.
     */
    public PublicKey resolveKey(String kid) throws Exception {
        try {
            refreshIfNeeded(kid, false);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            CachedKeys keys = keyCache;
            PublicKey cached = keys.get(kid);
            if (cached == null) {
                throw e;
            }
            log.warn("Failed to refresh JWKS from {}. Cached keys remain usable until {}.",
                     jwksUrl, keys.usableUntil(), e);
            return cached;
        }
        PublicKey cached = keyCache.get(kid);
        if (cached != null) {
            return cached;
        }
        // On-demand refresh for rotations
        refreshIfNeeded(kid, true);
        cached = keyCache.get(kid);
        if (cached != null) {
            return cached;
        }
        if (!keyCache.isUsable()) {
            throw new KeysUnavailableException();
        }
        throw new SecurityException("Unknown kid");
    }

    private void refreshIfNeeded(String kid, boolean force) throws Exception {
        if (!isRefreshAllowed(Fluxzero.currentTime(), force)) {
            return;
        }
        if (keyCache.get(kid) == null) {
            refreshLock.lock(); // the outcome of a running refresh decides whether the key is known
        } else if (!refreshLock.tryLock()) {
            return;
        }
        try {
            Instant now = Fluxzero.currentTime();
            if (!isRefreshAllowed(now, force)) {
                return;
            }
            nextAllowedFetch = now.plusSeconds(60); // rate limit: don’t allow another fetch for 60s
            JsonNode jwks = fetchJwks();
            replaceCache(jwks, now.plus(MAX_KEY_AGE));
            nextScheduledRefresh = Fluxzero.currentTime().plus(keyRefreshFrequency);
        } finally {
            refreshLock.unlock();
        }
    }

    private boolean isRefreshAllowed(Instant now, boolean force) {
        return (force || !now.isBefore(nextScheduledRefresh))
               && !now.isBefore(nextAllowedFetch); // rate limit applies always
    }

    private void replaceCache(JsonNode jwks, Instant usableUntil) throws Exception {
        Map<String, PublicKey> newCache = new HashMap<>();
        for (JsonNode keyNode : jwks.get("keys")) {
            String keyKid = keyNode.get("kid").asText();
            newCache.put(keyKid, buildRsaKey(keyNode));
        }
        if (newCache.isEmpty()) {
            throw new IOException("JWKS contained no keys");
        }
        keyCache = new CachedKeys(Map.copyOf(newCache), usableUntil);
    }

    private JsonNode fetchJwks() throws Exception {
        log.info("Fetching JWKS from {}", jwksUrl);
        HttpRequest request = HttpRequest.newBuilder(URI.create(jwksUrl)).GET().build();
        HttpResponse<String> resp = send(request);
        if (resp.statusCode() / 100 != 2) {
            throw new IOException("Failed to fetch JWKS: %s (status: %s)".formatted(resp.body(), resp.statusCode()));
        }
        return mapper.readTree(resp.body());
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        // Before JDK 26, HttpRequest#timeout does not cover the response body, so bound the exchange as a whole
        CompletableFuture<HttpResponse<String>> response =
                http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return response.get(fetchTimeout.toNanos(), NANOSECONDS);
        } catch (TimeoutException e) {
            throw new HttpTimeoutException("Fetching JWKS took longer than " + fetchTimeout);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        } finally {
            response.cancel(true); // releases the connection if the exchange has not completed
        }
    }

    private PublicKey buildRsaKey(JsonNode keyNode) throws Exception {
        BigInteger n = new BigInteger(1, base64UrlDecode(keyNode.get("n").asText()));
        BigInteger e = new BigInteger(1, base64UrlDecode(keyNode.get("e").asText()));

        var spec = new RSAPublicKeySpec(n, e);
        return KeyFactory.getInstance("RSA").generatePublic(spec);
    }

    private static byte[] base64UrlDecode(String s) {
        String padded = s.replace('-', '+').replace('_', '/');
        int mod = padded.length() % 4;
        if (mod == 2) {
            padded += "==";
        } else if (mod == 3) {
            padded += "=";
        }
        return Base64.getDecoder().decode(padded);
    }

    /** Signals that a token cannot be judged yet, because no usable keys have been fetched. */
    public static final class KeysUnavailableException extends IllegalStateException {
        private KeysUnavailableException() {
            super("No usable JWKS keys");
        }
    }

    private record CachedKeys(Map<String, PublicKey> keys, Instant usableUntil) {
        PublicKey get(String kid) {
            return isUsable() ? keys.get(kid) : null;
        }

        boolean isUsable() {
            return Fluxzero.currentTime().isBefore(usableUntil);
        }
    }

    /**
     * Represents the claims contained in a decoded JWT (JSON Web Token).
     * <p>
     * This class encapsulates the JSON structure of the claims within the JWT and provides helper methods to retrieve
     * specific claim values.
     * <p>
     * Thread-safe and immutable, as enforced by the `@Value` annotation.
     */
    @Value
    public static class JwtClaims {
        JsonNode json;

        /**
         * Retrieves the string value associated with the specified claim name from the JSON structure.
         *
         * @param name the name of the claim whose value needs to be retrieved
         * @return the string value of the specified claim, or null if the claim does not exist or is not a string
         */
        public String getString(String name) {
            return json.path(name).textValue();
        }
    }
}
