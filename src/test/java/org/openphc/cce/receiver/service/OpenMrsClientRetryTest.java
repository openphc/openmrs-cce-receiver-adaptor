package org.openphc.cce.receiver.service;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openphc.cce.receiver.config.RetryConfig;
import org.openphc.cce.receiver.model.RoutingResult;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

import java.util.function.Function;
import java.util.function.Supplier;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * Proves the retry rules of the four OpenMRS write calls.
 *
 * <p>The rules, the same for all four calls:
 * <ul>
 *   <li>A 5xx answer is retried. There are at most 3 calls in total.</li>
 *   <li>The waits between calls are 1 s, then 2 s.</li>
 *   <li>When every call fails with a 5xx, the caller gets that {@link HttpServerErrorException}.</li>
 *   <li>Any other failure is not retried. The caller gets a failed {@link RoutingResult}.</li>
 * </ul>
 *
 * <p>Retry only works through Spring's proxy. So the clients come from a real Spring
 * context with the real {@link RetryConfig}, not from {@code new}.
 */
class OpenMrsClientRetryTest {

    private static final String PATIENT_JSON = "{\"resourceType\":\"Patient\"}";
    private static final String OBS_JSON = "{\"concept\":\"c-1\"}";

    private static WireMockServer openMrs;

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
    void resetOpenMrs() {
        openMrs.resetAll();
    }

    private static RestClient restClientFor(String baseUrl) {
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(new SimpleClientHttpRequestFactory())
                .build();
    }

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(RetryConfig.class)
            .withBean("fhirRestClient", RestClient.class, () -> restClientFor(openMrs.baseUrl() + "/fhir"))
            .withBean("openmrsRestClient", RestClient.class, () -> restClientFor(openMrs.baseUrl() + "/rest"))
            .withBean(OpenMrsFhirClient.class)
            .withBean(OpenMrsRestClient.class);

    /** One of the four retried write calls, run against a client taken from the Spring context. */
    private record WriteCall(
            String name,
            Supplier<MappingBuilder> newStub,
            RequestPatternBuilder requested,
            Function<ApplicationContext, RoutingResult> call) {

        /** A fresh stub for this call's URL; a WireMock builder must not be reused. */
        MappingBuilder stub() {
            return newStub.get();
        }
    }

    private static WriteCall fhirCreate() {
        return new WriteCall("FHIR create",
                () -> post(urlEqualTo("/fhir/Patient")),
                postRequestedFor(urlEqualTo("/fhir/Patient")),
                context -> context.getBean(OpenMrsFhirClient.class).create("Patient", PATIENT_JSON));
    }

    private static WriteCall fhirUpdate() {
        return new WriteCall("FHIR update",
                () -> put(urlEqualTo("/fhir/Patient/p-1")),
                putRequestedFor(urlEqualTo("/fhir/Patient/p-1")),
                context -> context.getBean(OpenMrsFhirClient.class).update("Patient", "p-1", PATIENT_JSON));
    }

    private static WriteCall restCreate() {
        return new WriteCall("REST create",
                () -> post(urlEqualTo("/rest/obs")),
                postRequestedFor(urlEqualTo("/rest/obs")),
                context -> context.getBean(OpenMrsRestClient.class).create("/obs", OBS_JSON, "Observation"));
    }

    private static WriteCall restUpdate() {
        // update() puts the endpoint in a URI template variable, so its "/" goes out encoded as %2F.
        // That is how the client behaves today; this test only pins the retry rules.
        return new WriteCall("REST update",
                () -> put(urlEqualTo("/rest%2Fobs/o-1")),
                putRequestedFor(urlEqualTo("/rest%2Fobs/o-1")),
                context -> context.getBean(OpenMrsRestClient.class).update("/obs", "o-1", OBS_JSON, "Observation"));
    }

    // ---- shared checks -----------------------------------------------------------------------

    /** 5xx on every call: exactly 3 calls, waits of 1 s + 2 s, and the 5xx reaches the caller. */
    private void alwaysFiveHundredIsTriedThreeTimes(WriteCall writeCall) {
        openMrs.stubFor(writeCall.stub().willReturn(aResponse().withStatus(503).withBody("down")));

        contextRunner.run(context -> {
            long start = System.nanoTime();

            assertThatExceptionOfType(HttpServerErrorException.class)
                    .isThrownBy(() -> writeCall.call().apply(context))
                    .satisfies(error -> assertThat(error.getStatusCode().value()).isEqualTo(503));

            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            openMrs.verify(3, writeCall.requested());
            assertThat(elapsedMs).as("waits of 1000 ms and 2000 ms").isBetween(2900L, 10_000L);
        });
    }

    /** 503 once, then success: exactly 2 calls, and the caller gets the success result. */
    private void oneFiveHundredThenSuccess(WriteCall writeCall, String successBody, RoutingResult expected) {
        openMrs.stubFor(writeCall.stub().inScenario(writeCall.name())
                .whenScenarioStateIs("Started")
                .willReturn(aResponse().withStatus(503).withBody("down"))
                .willSetStateTo("up"));
        openMrs.stubFor(writeCall.stub().inScenario(writeCall.name())
                .whenScenarioStateIs("up")
                .willReturn(aResponse().withStatus(200).withBody(successBody)));

        contextRunner.run(context -> {
            RoutingResult result = writeCall.call().apply(context);

            assertThat(result).isEqualTo(expected);
            openMrs.verify(2, writeCall.requested());
        });
    }

    /** A failure that is not a 5xx: exactly 1 call, and the caller gets a failed result. */
    private RoutingResult notRetried(WriteCall writeCall, MappingBuilder stub) {
        openMrs.stubFor(stub);
        RoutingResult[] result = new RoutingResult[1];

        contextRunner.run(context -> {
            result[0] = writeCall.call().apply(context);
            openMrs.verify(1, writeCall.requested());
        });
        return result[0];
    }

    // ---- the four calls ----------------------------------------------------------------------

    @Nested
    @DisplayName("OpenMrsFhirClient.create")
    class FhirCreate {

        @Test
        void fiveHundredEveryTimeIsTriedThreeTimesThenThrown() {
            alwaysFiveHundredIsTriedThreeTimes(fhirCreate());
        }

        @Test
        void fiveHundredThenSuccessReturnsTheCreatedResult() {
            String body = "{\"id\":\"p-1\"}";
            oneFiveHundredThenSuccess(fhirCreate(), body,
                    RoutingResult.success("Patient", "p-1", "FHIR:/Patient", 201, body));
        }

        @Test
        void fourHundredIsNotRetriedAndAnswers502() {
            RoutingResult result = notRetried(fhirCreate(),
                    fhirCreate().stub().willReturn(aResponse().withStatus(400).withBody("bad")));

            assertThat(result.status()).isEqualTo("failed");
            assertThat(result.httpStatus()).isEqualTo(502);
            assertThat(result.route()).isEqualTo("FHIR:/Patient");
            assertThat(result.errorMessage()).startsWith("400");
        }

        @Test
        void unreadableAnswerIsNotRetriedAndAnswers502() {
            RoutingResult result = notRetried(fhirCreate(),
                    fhirCreate().stub().willReturn(aResponse().withStatus(201).withBody("not json")));

            assertThat(result.status()).isEqualTo("failed");
            assertThat(result.httpStatus()).isEqualTo(502);
        }

        @Test
        void brokenConnectionIsNotRetriedAndAnswers502() {
            RoutingResult result = notRetried(fhirCreate(),
                    fhirCreate().stub().willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertThat(result.status()).isEqualTo("failed");
            assertThat(result.httpStatus()).isEqualTo(502);
        }
    }

    @Nested
    @DisplayName("OpenMrsFhirClient.update")
    class FhirUpdate {

        @Test
        void fiveHundredEveryTimeIsTriedThreeTimesThenThrown() {
            alwaysFiveHundredIsTriedThreeTimes(fhirUpdate());
        }

        @Test
        void fiveHundredThenSuccessReturnsTheUpdatedResult() {
            String body = "{\"id\":\"p-1\"}";
            oneFiveHundredThenSuccess(fhirUpdate(), body,
                    RoutingResult.updated("Patient", "p-1", "FHIR:/Patient", 200, body));
        }

        @Test
        void fourHundredIsNotRetriedAndAnswers502() {
            RoutingResult result = notRetried(fhirUpdate(),
                    fhirUpdate().stub().willReturn(aResponse().withStatus(404).withBody("gone")));

            assertThat(result.status()).isEqualTo("failed");
            assertThat(result.httpStatus()).isEqualTo(502);
            assertThat(result.errorMessage()).startsWith("404");
        }

        @Test
        void brokenConnectionIsNotRetriedAndAnswers502() {
            RoutingResult result = notRetried(fhirUpdate(),
                    fhirUpdate().stub().willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertThat(result.status()).isEqualTo("failed");
            assertThat(result.httpStatus()).isEqualTo(502);
        }
    }

    @Nested
    @DisplayName("OpenMrsRestClient.create")
    class RestCreate {

        @Test
        void fiveHundredEveryTimeIsTriedThreeTimesThenThrown() {
            alwaysFiveHundredIsTriedThreeTimes(restCreate());
        }

        @Test
        void fiveHundredThenSuccessReturnsTheCreatedResult() {
            String body = "{\"uuid\":\"o-1\"}";
            oneFiveHundredThenSuccess(restCreate(), body,
                    RoutingResult.success("Observation", "o-1", "REST:/obs", 201, body));
        }

        @Test
        void fourHundredIsNotRetriedAndKeepsItsStatus() {
            RoutingResult result = notRetried(restCreate(),
                    restCreate().stub().willReturn(aResponse().withStatus(400).withBody("bad obs")));

            assertThat(result).isEqualTo(RoutingResult.failure("Observation", "REST:/obs", 400, "bad obs"));
        }

        @Test
        void unreadableAnswerIsNotRetriedAndAnswers502() {
            RoutingResult result = notRetried(restCreate(),
                    restCreate().stub().willReturn(aResponse().withStatus(201).withBody("not json")));

            assertThat(result.status()).isEqualTo("failed");
            assertThat(result.httpStatus()).isEqualTo(502);
        }

        @Test
        void brokenConnectionIsNotRetriedAndAnswers502() {
            RoutingResult result = notRetried(restCreate(),
                    restCreate().stub().willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertThat(result.status()).isEqualTo("failed");
            assertThat(result.httpStatus()).isEqualTo(502);
        }
    }

    @Nested
    @DisplayName("OpenMrsRestClient.update")
    class RestUpdate {

        @Test
        void fiveHundredEveryTimeIsTriedThreeTimesThenThrown() {
            alwaysFiveHundredIsTriedThreeTimes(restUpdate());
        }

        @Test
        void fiveHundredThenSuccessReturnsTheUpdatedResult() {
            String body = "{\"uuid\":\"o-1\"}";
            oneFiveHundredThenSuccess(restUpdate(), body,
                    RoutingResult.updated("Observation", "o-1", "REST:/obs", 200, body));
        }

        @Test
        void fourHundredIsNotRetriedAndKeepsItsStatus() {
            RoutingResult result = notRetried(restUpdate(),
                    restUpdate().stub().willReturn(aResponse().withStatus(409).withBody("conflict")));

            assertThat(result).isEqualTo(RoutingResult.failure("Observation", "REST:/obs", 409, "conflict"));
        }

        @Test
        void brokenConnectionIsNotRetriedAndAnswers502() {
            RoutingResult result = notRetried(restUpdate(),
                    restUpdate().stub().willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

            assertThat(result.status()).isEqualTo("failed");
            assertThat(result.httpStatus()).isEqualTo(502);
        }
    }
}
