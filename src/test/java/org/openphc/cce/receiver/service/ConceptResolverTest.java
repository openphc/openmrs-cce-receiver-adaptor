package org.openphc.cce.receiver.service;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ConceptResolverTest {

    private WireMockServer wm;
    private ConceptResolver resolver;

    @BeforeEach
    void setUp() {
        wm = new WireMockServer(options().dynamicPort());
        wm.start();
        resolver = new ConceptResolver(RestClient.builder().baseUrl(wm.baseUrl()).build());
    }

    @AfterEach
    void tearDown() {
        wm.stop();
    }

    private void stubExactName(String name, String body) {
        wm.stubFor(get(urlPathEqualTo("/concept")).withQueryParam("name", equalTo(name)).willReturn(okJson(body)));
    }

    private void stubFullText(String name, String body) {
        wm.stubFor(get(urlPathEqualTo("/concept")).withQueryParam("q", equalTo(name)).willReturn(okJson(body)));
    }

    @Test
    void findsTheConceptByExactName_whenTheSearchIndexMissesIt() {
        stubExactName("Diabetes mellitus", "{\"results\":[{\"uuid\":\"dm-uuid\",\"display\":\"Diabetes mellitus\"}]}");
        stubFullText("Diabetes mellitus", "{\"results\":[{\"uuid\":\"gdm-uuid\",\"display\":\"Gestational diabetes\"}]}");

        assertEquals("dm-uuid", resolver.searchConceptByName("Diabetes mellitus"));
        wm.verify(0, getRequestedFor(urlPathEqualTo("/concept")).withQueryParam("q", equalTo("Diabetes mellitus")));
    }

    @Test
    void exactName_prefersTheConceptDisplayedByThatName() {
        stubExactName("Diabetes", "{\"results\":["
                + "{\"uuid\":\"other\",\"display\":\"Diabetes mellitus\"},"
                + "{\"uuid\":\"wanted\",\"display\":\"Diabetes\"}]}");

        assertEquals("wanted", resolver.searchConceptByName("Diabetes"));
    }

    @Test
    void exactName_acceptsAConceptFoundBySynonym() {
        stubExactName("Diabetes", "{\"results\":[{\"uuid\":\"dm-uuid\",\"display\":\"Diabetes mellitus\"}]}");

        assertEquals("dm-uuid", resolver.searchConceptByName("Diabetes"));
    }

    @Test
    void fallsBackToFullTextSearch_withAnExactDisplayMatch() {
        stubExactName("NCD Referral", "{\"results\":[]}");
        stubFullText("NCD Referral", "{\"results\":["
                + "{\"uuid\":\"x\",\"display\":\"NCD Referral form\"},"
                + "{\"uuid\":\"ncd\",\"display\":\"NCD referral\"}]}");

        assertEquals("ncd", resolver.searchConceptByName("NCD Referral"));
    }

    @Test
    void fallsBackToFullTextSearch_whenTheExactLookupFails() {
        wm.stubFor(get(urlPathEqualTo("/concept")).withQueryParam("name", equalTo("Malaria")).willReturn(serverError()));
        stubFullText("Malaria", "{\"results\":[{\"uuid\":\"mal\",\"display\":\"Malaria\"}]}");

        assertEquals("mal", resolver.searchConceptByName("Malaria"));
    }

    @Test
    void returnsNull_whenNeitherLookupFindsIt_andCachesTheMiss() {
        stubExactName("Unknown thing", "{\"results\":[]}");
        stubFullText("Unknown thing", "{\"results\":[{\"uuid\":\"x\",\"display\":\"Unknown thing else\"}]}");

        assertNull(resolver.searchConceptByName("Unknown thing"));
        assertNull(resolver.searchConceptByName("Unknown thing"));
        wm.verify(1, getRequestedFor(urlPathEqualTo("/concept")).withQueryParam("name", equalTo("Unknown thing")));
    }

    @Test
    void cachesAHit() {
        stubExactName("Diabetes mellitus", "{\"results\":[{\"uuid\":\"dm-uuid\",\"display\":\"Diabetes mellitus\"}]}");

        resolver.searchConceptByName("Diabetes mellitus");
        assertEquals("dm-uuid", resolver.searchConceptByName("diabetes MELLITUS"));
        wm.verify(1, getRequestedFor(urlPathEqualTo("/concept")));
    }
}
