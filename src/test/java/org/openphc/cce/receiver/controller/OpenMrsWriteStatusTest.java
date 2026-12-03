package org.openphc.cce.receiver.controller;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openphc.cce.receiver.config.ReferralProperties;
import org.openphc.cce.receiver.exception.GlobalExceptionHandler;
import org.openphc.cce.receiver.service.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The delivery status when OpenMRS refuses the create or update itself. Here the
 * {@link OpenMrsRestClient} is real, and OpenMRS is a WireMock server.
 *
 * <ul>
 *   <li>OpenMRS could not answer (401 / 403: credentials or token failed; 408; 429): 503, so CCE
 *       retries. Expired credentials must not lose Patient, Encounter or Location deliveries.</li>
 *   <li>OpenMRS answered "no" (400 or 409 validation): 422, CCE gives up.</li>
 * </ul>
 */
class OpenMrsWriteStatusTest {

    private static final String PATH = "/api/v1/openmrs/fhir";
    private static final String LOCATION_UUID = "11111111-2222-3333-4444-555555555555";
    private static final String NEW_LOCATION = "{\"resourceType\":\"Location\",\"name\":\"Clinic\"}";
    private static final String KNOWN_LOCATION =
            "{\"resourceType\":\"Location\",\"id\":\"" + LOCATION_UUID + "\",\"name\":\"Clinic\"}";

    private static WireMockServer openMrs;
    private MockMvc mvc;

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
        RestClient openMrsClient = RestClient.builder()
                .baseUrl(openMrs.baseUrl())
                .requestFactory(new SimpleClientHttpRequestFactory())
                .build();
        FhirToRestTransformer transformer = mock(FhirToRestTransformer.class);
        when(transformer.transform(any(), eq("Location")))
                .thenReturn(new FhirToRestTransformer.TransformResult("/location", "{\"name\":\"Clinic\"}"));
        ResourceRouter router = new ResourceRouter(mock(ReferenceResolver.class), mock(ConceptResolver.class),
                mock(RequiredFieldEnricher.class), mock(PatientIdentifierEnricher.class), mock(VisitManager.class),
                transformer, new OpenMrsRestClient(openMrsClient), mock(OpenMrsFhirClient.class),
                new ReferralProperties(), mock(OpenMrsNotificationClient.class), mock(RecipientResolver.class));
        mvc = MockMvcBuilders
                .standaloneSetup(new InboundResourceController(
                        new InboundProcessingService(new BundleSplitter(), router)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private ResultActions deliver(String body) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.post(PATH).contentType("application/fhir+json").content(body));
    }

    @ParameterizedTest(name = "OpenMRS answering {0} to the create is a 503")
    @ValueSource(ints = {401, 403, 408, 429})
    void createCouldNotBeAnswered(int openMrsStatus) throws Exception {
        openMrs.stubFor(post(urlEqualTo("/location")).willReturn(aResponse().withStatus(openMrsStatus)));
        deliver(NEW_LOCATION)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.results[0].httpStatus").value(503));
    }

    @ParameterizedTest(name = "OpenMRS answering {0} to the create is a 422")
    @ValueSource(ints = {400, 409})
    void createRefused(int openMrsStatus) throws Exception {
        openMrs.stubFor(post(urlEqualTo("/location")).willReturn(aResponse().withStatus(openMrsStatus)
                .withHeader("Content-Type", "application/json").withBody("{\"error\":{\"message\":\"Invalid\"}}")));
        deliver(NEW_LOCATION)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.results[0].httpStatus").value(openMrsStatus));
    }

    @ParameterizedTest(name = "OpenMRS answering {0} to the update is a 503")
    @ValueSource(ints = {401, 403})
    void updateCouldNotBeAnswered(int openMrsStatus) throws Exception {
        openMrs.stubFor(get(urlMatching(".*" + LOCATION_UUID)).willReturn(aResponse().withStatus(200).withBody("{}")));
        openMrs.stubFor(put(urlMatching(".*" + LOCATION_UUID)).willReturn(aResponse().withStatus(openMrsStatus)));
        deliver(KNOWN_LOCATION).andExpect(status().isServiceUnavailable());
    }

    @ParameterizedTest(name = "OpenMRS answering {0} to the update is a 422")
    @ValueSource(ints = {400})
    void updateRefused(int openMrsStatus) throws Exception {
        openMrs.stubFor(get(urlMatching(".*" + LOCATION_UUID)).willReturn(aResponse().withStatus(200).withBody("{}")));
        openMrs.stubFor(put(urlMatching(".*" + LOCATION_UUID)).willReturn(aResponse().withStatus(openMrsStatus)));
        deliver(KNOWN_LOCATION).andExpect(status().isUnprocessableContent());
    }
}
