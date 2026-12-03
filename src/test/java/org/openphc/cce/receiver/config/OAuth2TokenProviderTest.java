package org.openphc.cce.receiver.config;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The token request the receiver sends. Every field is form-encoded, so a client secret or scope
 * with special characters reaches the token server unchanged.
 */
class OAuth2TokenProviderTest {

    /** A secret with every character that broke the old, unencoded form. */
    private static final String HARD_SECRET = "a&b+c=d%e f-é-ü";

    private static WireMockServer tokenServer;

    @BeforeAll
    static void start() {
        tokenServer = new WireMockServer(options().dynamicPort());
        tokenServer.start();
    }

    @AfterAll
    static void stop() {
        tokenServer.stop();
    }

    @BeforeEach
    void setUp() {
        tokenServer.resetAll();
        tokenServer.stubFor(post(urlEqualTo("/token"))
                .willReturn(okJson("{\"access_token\":\"abc\",\"expires_in\":300,\"token_type\":\"Bearer\"}")));
    }

    private static OAuth2TokenProvider providerWith(String clientId, String secret, String scope) {
        var oauth2 = new OpenMrsProperties.AuthProperties.OAuth2Properties(
                tokenServer.baseUrl() + "/token", clientId, secret, scope);
        var auth = new OpenMrsProperties.AuthProperties("oauth2", null, null, oauth2);
        return new OAuth2TokenProvider(new OpenMrsProperties(null, null, auth, null, 0));
    }

    /** The body the token server received. */
    private static String sentBody() {
        tokenServer.verify(1, postRequestedFor(urlEqualTo("/token")));
        return tokenServer.findAll(postRequestedFor(urlEqualTo("/token"))).getFirst().getBodyAsString();
    }

    /** The body the token server received, decoded as form fields, in order. */
    private static Map<String, String> sentFields() {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String pair : sentBody().split("&")) {
            String[] nameAndValue = pair.split("=", -1);
            assertThat(nameAndValue).as("one '=' per encoded field: " + pair).hasSize(2);
            fields.put(URLDecoder.decode(nameAndValue[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(nameAndValue[1], StandardCharsets.UTF_8));
        }
        return fields;
    }

    @Test
    @DisplayName("a secret with &, +, =, %, a space and non-ASCII characters arrives unchanged")
    void specialCharactersArriveUnchanged() {
        assertThat(providerWith("cce receiver&1", HARD_SECRET, "read").getAccessToken()).isEqualTo("abc");

        assertThat(sentFields()).containsExactly(
                Map.entry("grant_type", "client_credentials"),
                Map.entry("client_id", "cce receiver&1"),
                Map.entry("client_secret", HARD_SECRET),
                Map.entry("scope", "read"));
    }

    @Test
    @DisplayName("a scope with a space arrives as one field; the space is sent as +")
    void scopeWithSpace() {
        providerWith("receiver", "secret", "read write").getAccessToken();

        assertThat(sentFields()).containsEntry("scope", "read write").hasSize(4);
        assertThat(sentBody()).endsWith("&scope=read+write");
    }

    @ParameterizedTest(name = "scope [{0}] is left out")
    @NullSource
    @ValueSource(strings = {"", "   "})
    @DisplayName("a blank scope is left out")
    void blankScopeIsLeftOut(String scope) {
        providerWith("receiver", "secret", scope).getAccessToken();

        assertThat(sentFields()).containsOnlyKeys("grant_type", "client_id", "client_secret");
    }
}
