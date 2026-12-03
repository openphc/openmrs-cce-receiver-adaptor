package org.openphc.cce.receiver.config;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openphc.cce.receiver.exception.OpenMrsUnavailableException;
import org.openphc.cce.receiver.model.RoutingResult;
import org.openphc.cce.receiver.service.ConceptResolver;
import org.openphc.cce.receiver.service.OpenMrsRestClient;
import org.springframework.web.client.RestClient;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * With OAuth2, the receiver caches its OpenMRS token. When OpenMRS refuses that token (401), the
 * cached token is dropped, so the next try fetches a new one and succeeds. The client comes from
 * the real {@link RestClientConfig}.
 */
class BearerTokenInterceptorTest {

    private static WireMockServer server;
    private RestClient openMrsClient;
    private OpenMrsRestClient openMrs;

    @BeforeAll
    static void start() {
        server = new WireMockServer(options().dynamicPort());
        server.start();
    }

    @AfterAll
    static void stop() {
        server.stop();
    }

    @BeforeEach
    void setUp() {
        server.resetAll();
        var auth = new OpenMrsProperties.AuthProperties("oauth2", null, null,
                new OpenMrsProperties.AuthProperties.OAuth2Properties(server.baseUrl() + "/token", "receiver", "secret", null));
        var properties = new OpenMrsProperties(
                new OpenMrsProperties.RestProperties(server.baseUrl() + "/openmrs", 5000),
                new OpenMrsProperties.FhirProperties(server.baseUrl() + "/fhir", 5000),
                auth, null, 0);
        openMrsClient = new RestClientConfig(properties, new OAuth2TokenProvider(properties)).openmrsRestClient();
        openMrs = new OpenMrsRestClient(openMrsClient);

        // The token server hands out "old" first, then "new". Both are valid for an hour by the clock.
        server.stubFor(post(urlEqualTo("/token")).inScenario("tokens").whenScenarioStateIs("Started")
                .willReturn(okJson("{\"access_token\":\"old\",\"expires_in\":3600,\"token_type\":\"Bearer\"}")).willSetStateTo("rotated"));
        server.stubFor(post(urlEqualTo("/token")).inScenario("tokens").whenScenarioStateIs("rotated")
                .willReturn(okJson("{\"access_token\":\"new\",\"expires_in\":3600,\"token_type\":\"Bearer\"}")));
        // OpenMRS no longer accepts "old", and accepts "new".
        server.stubFor(post(urlEqualTo("/openmrs/location")).withHeader("Authorization", equalTo("Bearer new"))
                .willReturn(okJson("{\"uuid\":\"l-1\"}")));
    }

    private void openMrsRefusesTheOldToken(ResponseDefinitionBuilder refusal) {
        server.stubFor(post(urlEqualTo("/openmrs/location")).withHeader("Authorization", equalTo("Bearer old"))
                .willReturn(refusal));
    }

    private void refusedThenReAuthenticated() {
        RoutingResult refused = openMrs.create("/location", "{}", "Location");
        assertThat(refused.status()).isEqualTo("failed");
        assertThat(refused.httpStatus()).as("retryable, not a permanent 4xx").isGreaterThanOrEqualTo(500);

        RoutingResult next = openMrs.create("/location", "{}", "Location");
        assertThat(next.status()).isEqualTo("created");
        assertThat(next.resourceId()).isEqualTo("l-1");
        server.verify(2, postRequestedFor(urlEqualTo("/token")));
    }

    @Test
    @DisplayName("a 401 drops the cached token; the next call fetches a new one and succeeds")
    void unauthorizedFetchesANewToken() {
        openMrsRefusesTheOldToken(aResponse().withStatus(401));
        refusedThenReAuthenticated();
    }

    @Test
    @DisplayName("the same with a WWW-Authenticate header, which the JDK client reports as an exception")
    void unauthorizedWithChallengeFetchesANewToken() {
        openMrsRefusesTheOldToken(aResponse().withStatus(401).withHeader("WWW-Authenticate", "Bearer"));
        refusedThenReAuthenticated();
    }

    @Test
    @DisplayName("a token OpenMRS accepts is reused")
    void acceptedTokenIsReused() {
        server.stubFor(post(urlEqualTo("/openmrs/location")).withHeader("Authorization", equalTo("Bearer old"))
                .willReturn(okJson("{\"uuid\":\"l-1\"}")));
        openMrs.create("/location", "{}", "Location");
        openMrs.create("/location", "{}", "Location");
        server.verify(1, postRequestedFor(urlEqualTo("/token")));
    }

    /**
     * No token: the token server sent an answer without a usable token, or refused the client.
     * That is never OpenMRS refusing the resource, so both the create and a concept lookup must
     * end as a temporary failure (503), not as 422.
     */
    private void noTokenIsATemporaryFailure() {
        RoutingResult create = openMrs.create("/location", "{}", "Location");
        assertThat(create.status()).isEqualTo("failed");
        assertThat(create.httpStatus()).as("retryable, not a permanent 4xx").isGreaterThanOrEqualTo(500);

        assertThatExceptionOfType(OpenMrsUnavailableException.class)
                .isThrownBy(() -> new ConceptResolver(openMrsClient).searchConceptByName("Odd test"));
        server.verify(0, postRequestedFor(urlEqualTo("/openmrs/location")));
    }

    @ParameterizedTest(name = "token response {0} is a temporary failure")
    @ValueSource(strings = {"not json", "{\"token_type\":\"Bearer\",\"expires_in\":300}"})
    @DisplayName("a token response that is not JSON or has no access_token is a temporary failure, not a 4xx")
    void unusableTokenResponse(String tokenResponse) {
        server.stubFor(post(urlEqualTo("/token")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(tokenResponse)));
        noTokenIsATemporaryFailure();
    }

    @Test
    @DisplayName("the token server refusing the client (400 invalid_client) is a temporary failure, not OpenMRS's 400")
    void tokenServerRefusesTheClient() {
        server.stubFor(post(urlEqualTo("/token")).willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json").withBody("{\"error\":\"invalid_client\"}")));
        noTokenIsATemporaryFailure();
    }
}
