package org.openphc.cce.receiver.controller;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openphc.cce.receiver.config.DiscoveredConfig;
import org.openphc.cce.receiver.config.OpenMrsConfigDiscovery;
import org.openphc.cce.receiver.config.ReferralProperties;
import org.openphc.cce.receiver.exception.GlobalExceptionHandler;
import org.openphc.cce.receiver.model.RoutingResult;
import org.openphc.cce.receiver.service.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.ServerSocket;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The delivery status when the concept lookup fails. Here the {@link ConceptResolver} and the
 * {@link FhirToRestTransformer} are real, and OpenMRS is a WireMock server.
 *
 * <ul>
 *   <li>OpenMRS could not answer (down, 5xx, 401 / 403, 429): 503, so CCE retries.</li>
 *   <li>OpenMRS answered "no such concept" and refused to create it: 422, CCE gives up.</li>
 * </ul>
 */
class ConceptLookupStatusTest {

    private static final String PATH = "/api/v1/openmrs/fhir";
    private static final String CONCEPT_UUID = "11111111-2222-3333-4444-555555555555";

    /** An Observation with a LOINC code and no display name, so there is nothing to auto-create. */
    private static final String LOINC_OBSERVATION = """
            {"resourceType":"Observation","status":"final",
             "code":{"coding":[{"system":"http://loinc.org","code":"8480-6"}]},
             "valueQuantity":{"value":120}}""";

    /** An Observation with a display name, so an unknown concept is auto-created. */
    private static final String NAMED_OBSERVATION = """
            {"resourceType":"Observation","status":"final",
             "code":{"coding":[{"system":"http://loinc.org","code":"8480-6","display":"Odd test"}]},
             "valueQuantity":{"value":120}}""";

    /** An Observation that names an OpenMRS concept directly. */
    private static final String NATIVE_OBSERVATION = """
            {"resourceType":"Observation","status":"final",
             "code":{"coding":[{"system":"http://openmrs.org","code":"no-such-concept"}]},
             "valueQuantity":{"value":120}}""";

    private static final String NO_RESULTS = "{\"results\":[]}";

    private static WireMockServer openMrs;
    private OpenMrsRestClient restClient;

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
        restClient = mock(OpenMrsRestClient.class);
        when(restClient.create(anyString(), anyString(), anyString()))
                .thenReturn(RoutingResult.success("Observation", "obs-1", "REST:/obs", 201, "{}"));
    }

    private ResultActions deliver(String body) throws Exception {
        return deliver(openMrs.baseUrl(), body);
    }

    private ResultActions deliver(String openMrsUrl, String body) throws Exception {
        RestClient openMrsClient = RestClient.builder()
                .baseUrl(openMrsUrl)
                .requestFactory(new SimpleClientHttpRequestFactory())
                .build();
        ConceptResolver concepts = new ConceptResolver(openMrsClient);
        FhirToRestTransformer transformer = new FhirToRestTransformer(concepts, mock(DiscoveredConfig.class),
                mock(OpenMrsConfigDiscovery.class), openMrsClient, mock(PatientProvisioner.class),
                mock(ProviderResolver.class));
        ResourceRouter router = new ResourceRouter(mock(ReferenceResolver.class), concepts,
                mock(RequiredFieldEnricher.class), mock(PatientIdentifierEnricher.class), mock(VisitManager.class),
                transformer, restClient, mock(OpenMrsFhirClient.class), new ReferralProperties(),
                mock(OpenMrsNotificationClient.class), mock(RecipientResolver.class));
        MockMvc mvc = MockMvcBuilders
                .standaloneSetup(new InboundResourceController(
                        new InboundProcessingService(new BundleSplitter(), router)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        return mvc.perform(MockMvcRequestBuilders.post(PATH).contentType("application/fhir+json").content(body));
    }

    private static void sourceSearchAnswers(int status, String body) {
        openMrs.stubFor(get(urlPathEqualTo("/concept")).withQueryParam("source", equalTo("LOINC"))
                .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)));
    }

    @Test
    @DisplayName("a concept OpenMRS has is found, and the Observation is created (202)")
    void conceptFound() throws Exception {
        sourceSearchAnswers(200, "{\"results\":[{\"uuid\":\"" + CONCEPT_UUID + "\"}]}");
        deliver(LOINC_OBSERVATION).andExpect(status().isAccepted());
    }

    @Test
    @DisplayName("OpenMRS unreachable during the concept lookup is a 503, not a 422")
    void openMrsUnreachable() throws Exception {
        deliver("http://localhost:" + closedPort(), LOINC_OBSERVATION)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.results[0].httpStatus").value(503));
        verifyNoInteractions(restClient);
    }

    @ParameterizedTest(name = "OpenMRS answering {0} to the concept search is a 503")
    @ValueSource(ints = {500, 502, 503, 401, 403, 429})
    @DisplayName("OpenMRS 5xx, refused credentials (401/403) or too busy (429) during the concept search is a 503")
    void openMrsCannotAnswerTheSearch(int openMrsStatus) throws Exception {
        sourceSearchAnswers(openMrsStatus, "{}");
        deliver(LOINC_OBSERVATION)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.results[0].httpStatus").value(503));
        verifyNoInteractions(restClient);
    }

    @Test
    @DisplayName("OpenMRS answering 401 to the native concept lookup is a 503, not 'not found'")
    void nativeLookupUnauthorized() throws Exception {
        openMrs.stubFor(get(urlEqualTo("/concept/no-such-concept")).willReturn(aResponse().withStatus(401)));
        deliver(NATIVE_OBSERVATION).andExpect(status().isServiceUnavailable());
    }

    @Test
    @DisplayName("OpenMRS failing (500) while it auto-creates the concept is a 503")
    void autoCreateServerError() throws Exception {
        sourceSearchAnswers(200, NO_RESULTS);
        openMrs.stubFor(get(urlPathEqualTo("/concept")).withQueryParam("q", equalTo("Odd test"))
                .willReturn(okJson(NO_RESULTS)));
        openMrs.stubFor(post(urlEqualTo("/concept")).willReturn(aResponse().withStatus(500)));
        deliver(NAMED_OBSERVATION).andExpect(status().isServiceUnavailable());
    }

    @Test
    @DisplayName("OpenMRS answering 404 for a native concept is a 422")
    void nativeConceptNotFound() throws Exception {
        openMrs.stubFor(get(urlEqualTo("/concept/no-such-concept")).willReturn(aResponse().withStatus(404)));
        deliver(NATIVE_OBSERVATION)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.results[0].httpStatus").value(422));
        verifyNoInteractions(restClient);
    }

    @Test
    @DisplayName("an empty concept search with no name to create the concept from is a 422")
    void emptySearchNothingToCreate() throws Exception {
        sourceSearchAnswers(200, NO_RESULTS);
        deliver(LOINC_OBSERVATION)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.results[0].httpStatus").value(422));
        verifyNoInteractions(restClient);
    }

    @Test
    @DisplayName("empty concept searches and OpenMRS refusing (400) to create the concept is a 422")
    void emptySearchesAndCreateRefused() throws Exception {
        sourceSearchAnswers(200, NO_RESULTS);
        openMrs.stubFor(get(urlPathEqualTo("/concept")).withQueryParam("q", equalTo("Odd test"))
                .willReturn(okJson(NO_RESULTS)));
        openMrs.stubFor(post(urlEqualTo("/concept")).willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json").withBody("{\"error\":{\"message\":\"Invalid\"}}")));
        deliver(NAMED_OBSERVATION).andExpect(status().isUnprocessableContent());
        verifyNoInteractions(restClient);
    }

    /** A local port nothing listens on, so a connection is refused. */
    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
