package org.openphc.cce.receiver.service;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.receiver.config.NotificationProperties;
import org.openphc.cce.receiver.model.ResourceEntry;
import org.openphc.cce.receiver.model.RoutingResult;
import org.springframework.web.client.RestClient;

import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A FHIR {@code CommunicationRequest} (CCE care alert) becomes an OpenMRS alert. OpenMRS {@code /alert}
 * is WireMock; the notification client, recipient resolver and care alert service run for real.
 */
class CommunicationRequestHandlerTest {

    private static final ObjectMapper OM = JsonMapper.builder().build();
    private static final String DELIVERY_ID = "11111111-0000-4000-8000-000000000001";

    /** The shape the intelligence service delivers. */
    static final String ALERT = """
            {"resourceType":"CommunicationRequest","status":"active","priority":"urgent",
             "identifier":[{"system":"http://openphc.org/fhir/intelligence-delivery-id","value":"11111111-0000-4000-8000-000000000001"}],
             "subject":{"type":"Patient","identifier":{"system":"http://openphc.org/fhir/patient-upid","value":"NID-1001"}},
             "payload":[{"contentString":"Patient not checked in within 1 day of the referral"}],
             "recipient":[{"type":"Patient","identifier":{"system":"http://openphc.org/fhir/patient-upid","value":"NID-1001"}}],
             "extension":[
               {"url":"http://openphc.org/fhir/StructureDefinition/cce-severity","valueCode":"high"},
               {"url":"http://openphc.org/fhir/StructureDefinition/cce-step-status","valueCode":"not-started"},
               {"url":"http://openphc.org/fhir/StructureDefinition/cce-protocol-step-id","valueString":"check-in"},
               {"url":"http://openphc.org/fhir/StructureDefinition/cce-intelligence-action-id","valueString":"check-in-overdue"}]}""";

    private WireMockServer wm;
    private PatientProvisioner provisioner;
    private CommunicationRequestHandler handler;

    @BeforeEach
    void setUp() {
        wm = new WireMockServer(options().dynamicPort());
        wm.start();
        wm.stubFor(post("/alert").willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withBody("{\"uuid\":\"alert-uuid-1\"}")));

        NotificationProperties props = new NotificationProperties();
        props.getRecipients().setPolicy("static");
        props.getRecipients().setStaticUuids(List.of("user-1"));
        RestClient rest = RestClient.builder().baseUrl(wm.baseUrl()).build();
        CareAlertService careAlerts = new CareAlertService(
                new OpenMrsNotificationClient(rest, props), new RecipientResolver(rest, props));

        provisioner = mock(PatientProvisioner.class);
        when(provisioner.lookupOrCreate("NID-1001", CommunicationRequestHandler.PATIENT_ID_SYSTEM))
                .thenReturn("patient-uuid-1");
        handler = new CommunicationRequestHandler(careAlerts, provisioner);
    }

    @AfterEach
    void tearDown() {
        wm.stop();
    }

    private static JsonNode json(String s) throws Exception {
        return OM.readTree(s);
    }

    /** The notification payload (the alert's {@code text}) of the n-th /alert POST. */
    private JsonNode sentText(int n) throws Exception {
        var request = wm.findAll(postRequestedFor(urlEqualTo("/alert"))).get(n);
        return OM.readTree(OM.readTree(request.getBodyAsString()).path("text").asString());
    }

    @Test
    void maps_the_alert_text_severity_patient_step_and_action() throws Exception {
        RoutingResult result = handler.handle(json(ALERT), null);

        assertThat(result.status()).isEqualTo("created");
        assertThat(result.resourceType()).isEqualTo("CommunicationRequest");
        assertThat(result.resourceId()).isEqualTo("alert-uuid-1");
        assertThat(result.route()).isEqualTo("REST:/alert");

        JsonNode text = sentText(0);
        assertThat(text.path("type").asString()).isEqualTo("CCE_ALERT");
        assertThat(text.path("severity").asString()).isEqualTo("WARNING");
        assertThat(text.path("title").asString()).isEqualTo("Patient not checked in within 1 day of the referral");
        assertThat(text.path("body").asString())
                .isEqualTo("Patient NID-1001 · Step status: not-started · Step: check-in · Action: check-in-overdue");
        assertThat(text.path("link").asString()).isEqualTo("/openmrs/spa/patient/patient-uuid-1/chart");

        JsonNode body = OM.readTree(wm.findAll(postRequestedFor(urlEqualTo("/alert"))).get(0).getBodyAsString());
        assertThat(body.path("recipients").get(0).path("recipient").asString()).isEqualTo("user-1");
    }

    @Test
    void the_same_delivery_does_not_create_a_second_alert() throws Exception {
        assertThat(handler.handle(json(ALERT), null).status()).isEqualTo("created");

        RoutingResult again = handler.handle(json(ALERT), DELIVERY_ID);

        assertThat(again.status()).isEqualTo("duplicate");
        assertThat(again.resourceId()).isEqualTo("alert-uuid-1");
        wm.verify(1, postRequestedFor(urlEqualTo("/alert")));
    }

    @Test
    void without_a_delivery_identifier_the_header_is_the_dedupe_key() throws Exception {
        String noIdentifier = ALERT.replaceFirst("\"identifier\":\\[[^]]*],", "");

        assertThat(handler.handle(json(noIdentifier), "header-delivery-1").status()).isEqualTo("created");
        assertThat(handler.handle(json(noIdentifier), "header-delivery-1").status()).isEqualTo("duplicate");
        assertThat(handler.handle(json(noIdentifier), "header-delivery-2").status()).isEqualTo("created");
        wm.verify(2, postRequestedFor(urlEqualTo("/alert")));
    }

    @Test
    void an_unknown_patient_is_provisioned_and_the_alert_links_to_it() throws Exception {
        when(provisioner.lookupOrCreate("NID-NEW", CommunicationRequestHandler.PATIENT_ID_SYSTEM))
                .thenReturn("provisioned-uuid");

        RoutingResult result = handler.handle(json(ALERT.replace("NID-1001", "NID-NEW")), null);

        assertThat(result.status()).isEqualTo("created");
        assertThat(sentText(0).path("link").asString()).isEqualTo("/openmrs/spa/patient/provisioned-uuid/chart");
    }

    @Test
    void a_patient_that_cannot_be_resolved_still_gets_an_alert_without_a_link() throws Exception {
        when(provisioner.lookupOrCreate(anyString(), any())).thenReturn(null);

        RoutingResult result = handler.handle(json(ALERT), null);

        assertThat(result.status()).isEqualTo("created");
        JsonNode text = sentText(0);
        assertThat(text.path("body").asString()).startsWith("Patient NID-1001 (not registered in OpenMRS)");
        assertThat(text.has("link")).isFalse();
    }

    @Test
    void the_patient_comes_from_the_recipient_then_the_subject_reference() throws Exception {
        String recipientOnly = ALERT.replace(
                "\"subject\":{\"type\":\"Patient\",\"identifier\":{\"system\":\"http://openphc.org/fhir/patient-upid\",\"value\":\"NID-1001\"}},",
                "\"subject\":{\"type\":\"Patient\",\"identifier\":{\"system\":\"urn:other\",\"value\":\"X-9\"}},");
        assertThat(CommunicationRequestHandler.patient(json(recipientOnly)).value()).isEqualTo("NID-1001");

        JsonNode byReference = json("""
                {"resourceType":"CommunicationRequest","subject":{"reference":"Patient/aaaaaaaa-0000-4000-8000-000000000001"}}""");
        assertThat(CommunicationRequestHandler.patient(byReference).value())
                .isEqualTo("aaaaaaaa-0000-4000-8000-000000000001");

        // An OpenMRS uuid is used as it is: no lookup, no provisioning.
        when(provisioner.exists("aaaaaaaa-0000-4000-8000-000000000001")).thenReturn(true);
        handler.handle(json(ALERT.replace(
                "\"subject\":{\"type\":\"Patient\",\"identifier\":{\"system\":\"http://openphc.org/fhir/patient-upid\",\"value\":\"NID-1001\"}},",
                "\"subject\":{\"reference\":\"Patient/aaaaaaaa-0000-4000-8000-000000000001\"},")
                .replaceFirst(",\\s*\"recipient\":\\[[^]]*]", "")), null);
        verify(provisioner, never()).lookupOrCreate(anyString(), any());
        assertThat(sentText(0).path("link").asString())
                .isEqualTo("/openmrs/spa/patient/aaaaaaaa-0000-4000-8000-000000000001/chart");
    }

    @Test
    void a_uuid_that_is_not_an_openmrs_patient_is_resolved_as_an_identifier() throws Exception {
        // A sending system that uses UUIDs as its own patient ids: OpenMRS has no patient with that uuid.
        String upid = "bbbbbbbb-0000-4000-8000-000000000002";
        when(provisioner.exists(upid)).thenReturn(false);
        when(provisioner.lookupOrCreate(eq(upid), any())).thenReturn("provisioned-uuid");

        handler.handle(json(ALERT.replace(
                "\"subject\":{\"type\":\"Patient\",\"identifier\":{\"system\":\"http://openphc.org/fhir/patient-upid\",\"value\":\"NID-1001\"}},",
                "\"subject\":{\"reference\":\"Patient/" + upid + "\"},")
                .replaceFirst(",\\s*\"recipient\":\\[[^]]*]", "")), null);

        verify(provisioner).lookupOrCreate(eq(upid), any());
        assertThat(sentText(0).path("link").asString()).isEqualTo("/openmrs/spa/patient/provisioned-uuid/chart");
    }

    @Test
    void without_a_patient_it_fails_permanently_and_sends_nothing() throws Exception {
        RoutingResult result = handler.handle(json("""
                {"resourceType":"CommunicationRequest","payload":[{"contentString":"x"}]}"""), "d-1");

        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.httpStatus()).isEqualTo(422);
        wm.verify(0, postRequestedFor(urlEqualTo("/alert")));
    }

    @Test
    void without_text_the_alert_has_the_default_title() throws Exception {
        RoutingResult result = handler.handle(json(ALERT.replaceFirst("\"payload\":\\[[^]]*],", "")), null);

        assertThat(result.status()).isEqualTo("created");
        assertThat(sentText(0).path("title").asString()).isEqualTo("Care coordination alert");
        // Without a severity extension the alert is INFO.
        RoutingResult other = handler.handle(json(ALERT
                .replace(DELIVERY_ID, "22222222-0000-4000-8000-000000000002")
                .replace("{\"url\":\"http://openphc.org/fhir/StructureDefinition/cce-severity\",\"valueCode\":\"high\"},", "")),
                null);
        assertThat(other.status()).isEqualTo("created");
        assertThat(sentText(1).path("severity").asString()).isEqualTo("INFO");
    }

    @Test
    void an_openmrs_failure_is_retryable_and_not_remembered_as_sent() throws Exception {
        wm.stubFor(post("/alert").willReturn(aResponse().withStatus(503)));

        RoutingResult failed = handler.handle(json(ALERT), null);
        assertThat(failed.status()).isEqualTo("failed");
        // 503 makes the controller answer 503, so the sender retries.
        assertThat(failed.httpStatus()).isEqualTo(503);

        wm.stubFor(post("/alert").willReturn(aResponse().withStatus(201).withBody("{\"uuid\":\"alert-uuid-2\"}")));
        assertThat(handler.handle(json(ALERT), null).status()).isEqualTo("created");
    }

    @Test
    void the_router_sends_a_communication_request_to_the_handler_with_the_header_delivery_id() throws Exception {
        CommunicationRequestHandler mocked = mock(CommunicationRequestHandler.class);
        when(mocked.handle(any(), any())).thenReturn(
                RoutingResult.success("CommunicationRequest", "a-1", "REST:/alert", 201, null));
        ResourceRouter router = new ResourceRouter(mock(ReferenceResolver.class), mock(ConceptResolver.class),
                mock(RequiredFieldEnricher.class), mock(PatientIdentifierEnricher.class), mock(VisitManager.class),
                mock(FhirToRestTransformer.class), mock(OpenMrsRestClient.class), mock(OpenMrsFhirClient.class),
                new org.openphc.cce.receiver.config.ReferralProperties(), mock(OpenMrsNotificationClient.class),
                mock(RecipientResolver.class), mocked);

        List<RoutingResult> results = router.routeAll(
                List.of(new ResourceEntry("CommunicationRequest", ALERT, "POST", null)), "header-id");

        assertThat(results).singleElement().extracting(RoutingResult::status).isEqualTo("created");
        verify(mocked).handle(any(), org.mockito.ArgumentMatchers.eq("header-id"));
    }

}
