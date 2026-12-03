package org.openphc.cce.receiver.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openphc.cce.receiver.config.ReferralProperties;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import org.openphc.cce.receiver.exception.GlobalExceptionHandler;
import org.openphc.cce.receiver.exception.OpenMrsUnavailableException;
import org.openphc.cce.receiver.exception.ResourceTransformException;
import org.openphc.cce.receiver.model.RoutingResult;
import org.openphc.cce.receiver.service.*;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.HttpServerErrorException;
import tools.jackson.core.exc.JacksonIOException;
import tools.jackson.core.exc.StreamReadException;

import java.io.IOException;
import java.net.SocketTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The status codes the delivery endpoint answers with. cce-intelligence-service retries a delivery
 * answered 5xx and gives up on one answered 4xx, so a request that can never succeed must be 4xx and
 * only a genuine OpenMRS outage may be 5xx.
 */
class InboundResourceControllerStatusTest {

    private static final String PATH = "/api/v1/openmrs/fhir";

    private FhirToRestTransformer transformer;
    private OpenMrsRestClient restClient;
    private OpenMrsFhirClient fhirClient;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        transformer = mock(FhirToRestTransformer.class);
        restClient = mock(OpenMrsRestClient.class);
        fhirClient = mock(OpenMrsFhirClient.class);
        ResourceRouter router = new ResourceRouter(mock(ReferenceResolver.class), mock(ConceptResolver.class),
                mock(RequiredFieldEnricher.class), mock(PatientIdentifierEnricher.class), mock(VisitManager.class),
                transformer, restClient, fhirClient, new ReferralProperties(), mock(OpenMrsNotificationClient.class),
                mock(RecipientResolver.class));
        InboundProcessingService service = new InboundProcessingService(new BundleSplitter(), router);
        mvc = MockMvcBuilders.standaloneSetup(new InboundResourceController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private org.springframework.test.web.servlet.ResultActions deliver(String body) throws Exception {
        return mvc.perform(post(PATH).contentType("application/fhir+json").content(body));
    }

    @Test
    @DisplayName("a body that is not JSON is a 400")
    void notJson() throws Exception {
        deliver("{not json").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("FHIR_PARSING_ERROR"));
    }

    @Test
    @DisplayName("a JSON object that is no FHIR resource is a 400, and OpenMRS is not called")
    void notAResource() throws Exception {
        deliver("{}").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("FHIR_PARSING_ERROR"));
        deliver("[]").andExpect(status().isBadRequest());
        verifyNoInteractions(restClient, fhirClient);
    }

    @Test
    @DisplayName("a resource type the receiver cannot handle (CommunicationRequest) is a 422, and OpenMRS is not called")
    void unsupportedType() throws Exception {
        deliver("{\"resourceType\":\"CommunicationRequest\",\"status\":\"active\"}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.results[0].httpStatus").value(422));
        verifyNoInteractions(restClient, fhirClient, transformer);
    }

    @Test
    @DisplayName("a resource OpenMRS answered it cannot map (no such concept) is a 422, not a 503")
    void transformFailure() throws Exception {
        when(transformer.transform(any(), eq("Observation"))).thenThrow(new ResourceTransformException("no concept"));
        deliver("{\"resourceType\":\"Observation\"}").andExpect(status().isUnprocessableContent());
    }

    @Test
    @DisplayName("a mapping that fails because OpenMRS could not answer a lookup is a 503, not a 422")
    void transformLookupUnavailable() throws Exception {
        when(transformer.transform(any(), eq("Observation")))
                .thenThrow(new OpenMrsUnavailableException("concept search failed", new IOException("Connection refused")));
        deliver("{\"resourceType\":\"Observation\"}")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.results[0].httpStatus").value(503));
    }

    @Test
    @DisplayName("OpenMRS answering 5xx after the client's own retries stays a 503, so CCE retries it")
    void openMrsDownIsRetryable() throws Exception {
        when(transformer.transform(any(), eq("Observation")))
                .thenReturn(new FhirToRestTransformer.TransformResult("/obs", "{}"));
        when(restClient.create(anyString(), anyString(), anyString()))
                .thenThrow(HttpServerErrorException.create(HttpStatus.BAD_GATEWAY, "Bad Gateway", null, null, null));
        deliver("{\"resourceType\":\"Observation\"}").andExpect(status().isServiceUnavailable());
    }

    @Test
    @DisplayName("OpenMRS unreachable (failure result 502) stays a 503")
    void openMrsUnreachableIsRetryable() throws Exception {
        when(transformer.transform(any(), eq("Observation")))
                .thenReturn(new FhirToRestTransformer.TransformResult("/obs", "{}"));
        when(restClient.create(anyString(), anyString(), anyString()))
                .thenReturn(RoutingResult.failure("Observation", "REST:/obs", 502, "Connection refused"));
        deliver("{\"resourceType\":\"Observation\"}").andExpect(status().isServiceUnavailable());
    }

    @Test
    @DisplayName("GET on the delivery endpoint is a 405")
    void getIsNotAllowed() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isMethodNotAllowed());
    }

    @Test
    @DisplayName("an unknown path is a 404")
    void unknownPath() throws Exception {
        mvc.perform(post("/api/v1/no-such-path").contentType("application/json").content("{}"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("a body cut off by a network fault (read timeout) is a 408, so CCE sends it again")
    void cutOffBody() throws Exception {
        mvc.perform(post(PATH).contentType("application/fhir+json").content("{\"resourceType\":\"Observation\"}")
                        .with(InboundResourceControllerStatusTest::bodyTimesOut))
                .andExpect(status().isRequestTimeout())
                .andExpect(jsonPath("$.error").value("REQUEST_BODY_INCOMPLETE"));
        verifyNoInteractions(restClient, fhirClient, transformer);
    }

    @Test
    @DisplayName("an empty body is still a 400")
    void emptyBody() throws Exception {
        deliver("").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("FHIR_PARSING_ERROR"));
    }

    @Test
    @DisplayName("a Jackson parse error while reading the body is a 400, a Jackson-wrapped I/O error is a 408")
    void jacksonFailuresWhileReadingTheBody() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        HttpInputMessage body = new MockHttpInputMessage(new byte[0]);

        var parseError = new HttpMessageNotReadableException("JSON parse error",
                new StreamReadException("Unexpected character ('x')"), body);
        assertThat(handler.handleNotReadable(parseError).getStatusCode().value()).isEqualTo(400);

        var ioError = new HttpMessageNotReadableException("I/O error",
                JacksonIOException.construct(new SocketTimeoutException("Read timed out")), body);
        assertThat(handler.handleNotReadable(ioError).getStatusCode().value()).isEqualTo(408);
    }

    /** Replaces the request body with a stream that fails like a socket read timeout. */
    private static MockHttpServletRequest bodyTimesOut(MockHttpServletRequest request) {
        MockHttpServletRequest timingOut = spy(request);
        doReturn(new TimingOutStream()).when(timingOut).getInputStream();
        return timingOut;
    }

    private static final class TimingOutStream extends ServletInputStream {
        @Override
        public int read() throws IOException {
            throw new SocketTimeoutException("Read timed out");
        }

        @Override
        public boolean isFinished() {
            return false;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
        }
    }

    @Test
    @DisplayName("an unsupported content type is a 415")
    void wrongMediaType() throws Exception {
        mvc.perform(post(PATH).contentType("text/plain").content("{}")).andExpect(status().isUnsupportedMediaType());
    }
}
