package demo;

import static org.junit.jupiter.api.Assertions.*;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jwt.proc.BadJWTException;
import java.net.URI;
import java.util.Date;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OAuthTest {
    private static final String CALLBACK = "http://127.0.0.1:1455/auth/callback";
    private static final String CLIENT = "oaiapp_demo";

    private Map<String, String> authorize(OAuth oauth) throws Exception {
        return OAuth.query(URI.create(oauth.authorizationUrl("urn:uuid:" + java.util.UUID.randomUUID()))
                .getRawQuery());
    }

    @Test
    void registrationBindsCallbackToTheAttemptAndIssuedClient() throws Exception {
        var oauth = new OAuth(CALLBACK, null);
        var request = authorize(oauth);
        assertEquals("dynamic_agent_client", request.get("client_id"));
        String state = request.get("state");
        assertThrows(
                Demo.Failure.class, () -> oauth.client(Map.of("state", "invalid", "code", "abc", "client_id", CLIENT)));
        assertThrows(Demo.Failure.class, () -> oauth.client(Map.of("state", state, "code", "abc")));
        assertThrows(Demo.Failure.class, () -> oauth.client(Map.of("state", state, "error", "access_denied")));
        assertEquals(CLIENT, oauth.client(Map.of("state", state, "code", "abc", "client_id", CLIENT)));
        assertThrows(IllegalArgumentException.class, () -> OAuth.query("state=abc&state=def"));
    }

    @Test
    void returningClientCannotBeReplacedByCallback() throws Exception {
        var oauth = new OAuth(CALLBACK, CLIENT);
        var request = authorize(oauth);
        assertEquals(CLIENT, request.get("client_id"));
        assertFalse(request.containsKey("agent_name_hint"));
        String state = request.get("state");
        assertEquals(CLIENT, oauth.client(Map.of("state", state, "code", "abc")));
        assertThrows(
                Demo.Failure.class, () -> oauth.client(Map.of("state", state, "code", "abc", "client_id", "other")));
    }

    @Test
    void signedIdentityNeedsMatchingNonceAudienceAndDirectUsageGrant() throws Exception {
        var oauth = new OAuth(CALLBACK, null);
        var request = authorize(oauth);
        var key = new RSAKeyGenerator(2048).keyID("test-key").generate();
        var keys = new ImmutableJWKSet<SecurityContext>(new JWKSet(key.toPublicJWK()));
        var claims = new JWTClaimsSet.Builder()
                .issuer(OAuth.ISSUER)
                .subject("demo")
                .audience(CLIENT)
                .claim("nonce", request.get("nonce"))
                .issueTime(new Date())
                .expirationTime(new Date(System.currentTimeMillis() + 120000))
                .build();
        var jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test-key").build(), claims);
        jwt.sign(new RSASSASigner(key));
        var token = OAuth.JSON
                .createObjectNode()
                .put("scope", "openid " + OAuth.GRANT)
                .put("access_token", "test")
                .put("id_token", jwt.serialize());
        assertEquals("demo", oauth.verify(token, CLIENT, keys));
        assertThrows(BadJWTException.class, () -> oauth.verify(token, "other", keys));
        assertThrows(BadJWTException.class, () -> new OAuth(CALLBACK, null).verify(token, CLIENT, keys));
        token.put("scope", "openid");
        assertThrows(Demo.Failure.class, () -> oauth.verify(token, CLIENT, keys));
    }
}
