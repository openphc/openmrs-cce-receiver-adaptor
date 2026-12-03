package org.openphc.cce.receiver.service;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openphc.cce.receiver.exception.OpenMrsUnavailableException;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * What the concept cache keeps. Only a real answer from OpenMRS is cached. A failed lookup is not,
 * so after OpenMRS recovers the lookup runs again and no duplicate concept is created.
 */
class ConceptResolverTest {

    private static final String CONCEPT_UUID = "11111111-2222-3333-4444-555555555555";
    private static final String NO_RESULTS = "{\"results\":[]}";

    /** A LOINC code OpenMRS does not map, with a display name to search and create by. */
    private static final JsonNode ODD_TEST = JsonMapper.builder().build().readTree("""
            {"coding":[{"system":"http://loinc.org","code":"0000-0","display":"Odd test"}]}""");

    private static WireMockServer openMrs;
    private ConceptResolver concepts;

    @BeforeAll
    static void startOpenMrs() {
        openMrs = new WireMockServer(options().dynamicPort());
        openMrs.start();
    }

    @AfterAll
    static void stopOpenMrs() {
        openMrs.stop();
    }

    @BeforeEach
    void setUp() {
        openMrs.resetAll();
        concepts = new ConceptResolver(RestClient.builder()
                .baseUrl(openMrs.baseUrl())
                .requestFactory(new SimpleClientHttpRequestFactory())
                .build());
        openMrs.stubFor(get(urlPathEqualTo("/concept")).withQueryParam("source", equalTo("LOINC"))
                .willReturn(okJson(NO_RESULTS)));
    }

    private static void nameSearchAnswers(int status, String body) {
        openMrs.stubFor(get(urlPathEqualTo("/concept")).withQueryParam("q", equalTo("Odd test"))
                .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)));
    }

    @Test
    @DisplayName("a failed name search is not cached: after OpenMRS recovers the concept is found, not created again")
    void failedNameSearchIsNotCached() {
        nameSearchAnswers(503, "{}");
        assertThatExceptionOfType(OpenMrsUnavailableException.class)
                .isThrownBy(() -> concepts.resolveConceptUuid(ODD_TEST));

        nameSearchAnswers(200, "{\"results\":[{\"uuid\":\"" + CONCEPT_UUID + "\",\"display\":\"Odd test\"}]}");
        assertThat(concepts.resolveConceptUuid(ODD_TEST)).isEqualTo(CONCEPT_UUID);

        openMrs.verify(2, getRequestedFor(urlPathEqualTo("/concept")).withQueryParam("q", equalTo("Odd test")));
        openMrs.verify(0, postRequestedFor(urlEqualTo("/concept")));
    }

    @Test
    @DisplayName("a failed source search is not cached either")
    void failedSourceSearchIsNotCached() {
        openMrs.stubFor(get(urlPathEqualTo("/concept")).withQueryParam("source", equalTo("LOINC"))
                .willReturn(aResponse().withStatus(401)));
        assertThatExceptionOfType(OpenMrsUnavailableException.class)
                .isThrownBy(() -> concepts.resolveConceptUuid(ODD_TEST));

        openMrs.stubFor(get(urlPathEqualTo("/concept")).withQueryParam("source", equalTo("LOINC"))
                .willReturn(okJson("{\"results\":[{\"uuid\":\"" + CONCEPT_UUID + "\"}]}")));
        assertThat(concepts.resolveConceptUuid(ODD_TEST)).isEqualTo(CONCEPT_UUID);
    }

    @Test
    @DisplayName("an auto-created concept is remembered by name, so the next resource does not create it again")
    void autoCreatedConceptIsRemembered() {
        nameSearchAnswers(200, NO_RESULTS);
        openMrs.stubFor(post(urlEqualTo("/concept")).willReturn(okJson("{\"uuid\":\"" + CONCEPT_UUID + "\"}")));

        assertThat(concepts.resolveConceptUuid(ODD_TEST)).isEqualTo(CONCEPT_UUID);
        assertThat(concepts.resolveConceptUuid(ODD_TEST)).isEqualTo(CONCEPT_UUID);

        openMrs.verify(1, postRequestedFor(urlEqualTo("/concept")));
        // OpenMRS's "no such concept" answer to the source search is cached: asked once only.
        openMrs.verify(1, getRequestedFor(urlPathEqualTo("/concept")).withQueryParam("source", equalTo("LOINC")));
    }
}
