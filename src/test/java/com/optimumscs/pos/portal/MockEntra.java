package com.optimumscs.pos.portal;

import com.nimbusds.jose.JOSEException;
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

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * T3-1, TESTS ONLY: a local stand-in for Microsoft Entra ID's token and key endpoints, so the portal's real sign-in
 * runs with no network (the JDK's HttpServer on 127.0.0.1). Each code swap returns an ID token signed with a test RSA
 * key, with the claims and nonce the test set; every token request's form is kept for the test to check.
 */
final class MockEntra implements AutoCloseable {
    static final String TENANT = "tenant-under-test";
    static final String CLIENT_ID = "client-under-test";

    private final HttpServer server;
    private final RSAKey key;
    private final String accessToken = "access-token-TEST-ONLY-" + UUID.randomUUID();
    private final List<Map<String, String>> tokenRequests = new CopyOnWriteArrayList<>();
    private final List<String> idTokens = new CopyOnWriteArrayList<>();
    private volatile Map<String, Object> nextClaims = Map.of();
    private volatile String nextNonce;
    private volatile String nextIssuer;

    MockEntra() {
        try {
            key = new RSAKeyGenerator(2048).keyID("test-key").generate();
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (JOSEException | IOException e) {
            throw new IllegalStateException(e);
        }
        var keys = new JWKSet(key.toPublicJWK()).toString();
        server.createContext("/" + TENANT + "/discovery/v2.0/keys", exchange -> respond(exchange, keys));
        server.createContext("/" + TENANT + "/oauth2/v2.0/token", this::token);
        server.start();
    }

    String authority() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    String issuer() {
        return authority() + "/" + TENANT + "/v2.0";
    }

    /** The ID token the next code swap returns: these claims (and the standard ones) for the request with this nonce. */
    void nextSignIn(Map<String, Object> claims, String nonce, String issuer) {
        nextClaims = claims;
        nextNonce = nonce;
        nextIssuer = issuer;
    }

    Map<String, String> lastTokenRequest() {
        return tokenRequests.get(tokenRequests.size() - 1);
    }

    String accessToken() {
        return accessToken;
    }

    List<String> idTokens() {
        return List.copyOf(idTokens);
    }

    private void token(HttpExchange exchange) throws IOException {
        var form = new LinkedHashMap<String, String>();
        for (var pair : new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&")) {
            var at = pair.indexOf('=');
            if (at > 0) {
                form.put(URLDecoder.decode(pair.substring(0, at), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(at + 1), StandardCharsets.UTF_8));
            }
        }
        tokenRequests.add(form);
        var now = Instant.now();
        var claims = new JWTClaimsSet.Builder().issuer(nextIssuer).subject("subject-" + nextClaims.get("oid"))
                .audience(CLIENT_ID).issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(3600)))
                .claim("nonce", nextNonce);
        nextClaims.forEach(claims::claim);
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims.build());
        try {
            jwt.sign(new RSASSASigner(key));
        } catch (JOSEException e) {
            throw new IOException(e);
        }
        var idToken = jwt.serialize();
        idTokens.add(idToken);
        respond(exchange, "{\"access_token\":\"" + accessToken + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,"
                + "\"scope\":\"openid profile email\",\"id_token\":\"" + idToken + "\"}");
    }

    private static void respond(HttpExchange exchange, String json) throws IOException {
        var body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(200, body.length);
        try (var out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
