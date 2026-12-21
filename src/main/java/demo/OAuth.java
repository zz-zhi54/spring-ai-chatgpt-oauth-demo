package demo;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

final class OAuth {
    static final String ISSUER = "https://auth.openai.com";
    static final String API = "https://api.openai.com/v1";
    static final String GRANT = "chatgpt.tokens.use.direct";
    static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    private final String state = random();
    private final String nonce = random();
    private final String verifier = random();
    private final String callback;
    private final String savedClient;

    OAuth(String callback, String savedClient) {
        this.callback = callback;
        this.savedClient = savedClient;
    }

    static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String form(Map<String, String> params) {
        return params.entrySet().stream()
                .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), UTF_8))
                .collect(Collectors.joining("&"));
    }

    String authorizationUrl(String host) throws Exception {
        var params = new LinkedHashMap<String, String>();
        params.put("response_type", "code");
        params.put("client_id", savedClient == null ? "dynamic_agent_client" : savedClient);
        if (savedClient == null) params.put("agent_name_hint", "Spring AI ChatGPT OAuth Demo");
        params.put("ext_agent_host_id", host);
        params.put("redirect_uri", callback);
        params.put("scope", "openid profile email offline_access resource.invoke " + GRANT);
        params.put("resource", API);
        params.put("state", state);
        params.put("nonce", nonce);
        params.put("code_challenge_method", "S256");
        params.put(
                "code_challenge",
                Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(UTF_8))));
        return ISSUER + "/api/accounts/authorize?" + form(params);
    }

    static Map<String, String> query(String raw) {
        Map<String, String> result = new HashMap<>();
        if (raw != null)
            for (String pair : raw.split("&")) {
                String[] kv = pair.split("=", 2);
                if (kv.length != 2
                        || result.put(URLDecoder.decode(kv[0], UTF_8), URLDecoder.decode(kv[1], UTF_8)) != null)
                    throw new IllegalArgumentException();
            }
        return result;
    }

    boolean matches(Map<String, String> params) {
        return state.equals(params.get("state"));
    }

    String client(Map<String, String> params) {
        Demo.check(matches(params), "OAuth state mismatch");
        Demo.check(!params.containsKey("error"), "Authorization was denied or failed.");
        String id = params.getOrDefault("client_id", savedClient);
        Demo.check(
                id != null
                        && !id.isBlank()
                        && !id.equals("dynamic_agent_client")
                        && (savedClient == null || savedClient.equals(id)),
                "Missing or mismatched issued client ID");
        Demo.check(!params.getOrDefault("code", "").isBlank(), "Missing authorization code");
        return id;
    }

    HttpRequest exchangeRequest(Map<String, String> params) {
        String body = form(Map.of(
                "client_id",
                client(params),
                "grant_type",
                "authorization_code",
                "code",
                params.get("code"),
                "code_verifier",
                verifier,
                "resource",
                API,
                "redirect_uri",
                callback));
        return HttpRequest.newBuilder(URI.create(ISSUER + "/api/accounts/oauth/token"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    String verify(JsonNode token, String client, JWKSource<SecurityContext> keys) throws Exception {
        Demo.check(Arrays.asList(token.path("scope").asText().split("\\s+")).contains(GRANT), "ChatGPT plan permission was not granted.");
        Demo.check(!token.path("access_token").asText("").isBlank(), "Missing access token");
        var jwt = new DefaultJWTProcessor<SecurityContext>();
        jwt.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, keys));
        var expected =
                new JWTClaimsSet.Builder().issuer(ISSUER).claim("nonce", nonce).build();
        jwt.setJWTClaimsSetVerifier(new DefaultJWTClaimsVerifier<>(client, expected, Set.of("sub", "exp", "iat")));
        var claims = jwt.process(token.path("id_token").asText(), null);
        String azp = claims.getStringClaim("azp");
        Demo.check((azp == null && claims.getAudience().size() == 1) || client.equals(azp), "ID token authorized party mismatch");
        return claims.getSubject();
    }

    static JWKSource<SecurityContext> keys() throws Exception {
        return JWKSourceBuilder.<SecurityContext>create(
                        URI.create(ISSUER + "/.well-known/jwks.json").toURL(),
                        new DefaultResourceRetriever(10000, 10000, 1000000))
                .build();
    }

    static JsonNode send(HttpClient http, HttpRequest request, String stage) throws Exception {
        var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        Demo.check(response.statusCode() == 200, stage + " HTTP " + response.statusCode());
        return JSON.readTree(response.body());
    }

    static String model(HttpClient http, String access) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(API + "/models"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + access)
                .GET()
                .build();
        var catalog = send(http, request, "Model list");
        for (var entry : catalog.path("models")) {
            String slug = entry.path("slug").asText("");
            if ("list".equals(entry.path("visibility").asText()) && slug.matches("[a-zA-Z0-9._-]+")) return slug;
        }
        throw new Demo.Failure("No visible models in the account catalog.");
    }
}
