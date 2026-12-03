package org.openphc.cce.receiver.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openphc.cce.receiver.exception.OAuth2TokenException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/** Reading an OAuth2 token response. */
class OAuth2TokenResponseTest {

    @Test
    @DisplayName("compact JSON, as most token servers send it")
    void compactJson() {
        OAuth2TokenResponse token = OAuth2TokenResponse.read(
                "{\"access_token\":\"abc\",\"expires_in\":300,\"token_type\":\"Bearer\"}");
        assertThat(token.accessToken()).isEqualTo("abc");
        assertThat(token.lifetimeSeconds()).isEqualTo(300);
    }

    @Test
    @DisplayName("JSON with spaces and line breaks")
    void spacedJson() {
        OAuth2TokenResponse token = OAuth2TokenResponse.read(
                "{\n  \"access_token\" : \"abc\",\n  \"expires_in\" : 3600\n}");
        assertThat(token.accessToken()).isEqualTo("abc");
        assertThat(token.lifetimeSeconds()).isEqualTo(3600);
    }

    @Test
    @DisplayName("expires_in as a numeric string")
    void expiresInAsString() {
        assertThat(OAuth2TokenResponse.read("{\"access_token\":\"abc\",\"expires_in\":\"600\"}").lifetimeSeconds())
                .isEqualTo(600);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "{\"access_token\":\"abc\"}",
            "{\"access_token\":\"abc\",\"expires_in\":null}",
            "{\"access_token\":\"abc\",\"expires_in\":\"soon\"}",
            "{\"access_token\":\"abc\",\"expires_in\":0}",
            "{\"access_token\":\"abc\",\"expires_in\":-5}"})
    @DisplayName("expires_in missing or not usable gives the default lifetime")
    void expiresInNotUsable(String body) {
        OAuth2TokenResponse token = OAuth2TokenResponse.read(body);
        assertThat(token.accessToken()).isEqualTo("abc");
        assertThat(token.lifetimeSeconds()).isEqualTo(OAuth2TokenResponse.DEFAULT_LIFETIME_SECONDS);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"{\"expires_in\":300}", "{\"access_token\":\"\",\"expires_in\":300}"})
    @DisplayName("no access_token fails")
    void noAccessToken(String body) {
        assertThatExceptionOfType(OAuth2TokenException.class)
                .isThrownBy(() -> OAuth2TokenResponse.read(body))
                .withMessageContaining("no access_token");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"not json secret-abc", "<html>Bad Gateway</html>", ""})
    @DisplayName("a body that is not JSON fails, and the message does not quote the body")
    void notJson(String body) {
        assertThatExceptionOfType(OAuth2TokenException.class)
                .isThrownBy(() -> OAuth2TokenResponse.read(body))
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("secret-abc"));
    }
}
