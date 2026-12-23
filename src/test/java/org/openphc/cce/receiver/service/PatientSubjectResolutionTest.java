package org.openphc.cce.receiver.service;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.receiver.config.DiscoveredConfig;
import org.openphc.cce.receiver.config.ReferralProperties;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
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
 * A UUID-shaped patient reference is the OpenMRS patient only when OpenMRS has a patient with that UUID. Sending
 * systems may use UUIDs as their own patient ids; such a patient is found by identifier, or provisioned.
 */
class PatientSubjectResolutionTest {

    private static final String KNOWN = "aaaaaaaa-0000-4000-8000-000000000001";
    private static final String SOURCE_ID = "bbbbbbbb-0000-4000-8000-000000000002";

    private WireMockServer wm;
    private PatientProvisioner realProvisioner;

    @BeforeEach
    void setUp() {
        wm = new WireMockServer(options().dynamicPort());
        wm.start();
        RestClient client = RestClient.builder().baseUrl(wm.baseUrl()).build();
        realProvisioner = new PatientProvisioner(client, new DiscoveredConfig(), null,
                mock(PatientDemographicsLookup.class), "national-id");
    }

    @AfterEach
    void tearDown() {
        wm.stop();
    }

    @Test
    void exists_is_true_for_an_openmrs_patient_false_on_404_and_true_when_openmrs_fails() {
        wm.stubFor(get(urlPathEqualTo("/patient/" + KNOWN)).willReturn(okJson("{\"uuid\":\"" + KNOWN + "\"}")));
        wm.stubFor(get(urlPathEqualTo("/patient/" + SOURCE_ID)).willReturn(aResponse().withStatus(404)
                .withHeader("Content-Type", "application/json").withBody("{\"error\":{\"message\":\"not found\"}}")));
        String failing = "cccccccc-0000-4000-8000-000000000003";
        wm.stubFor(get(urlPathEqualTo("/patient/" + failing)).willReturn(aResponse().withStatus(500)));

        assertThat(realProvisioner.exists(KNOWN)).isTrue();
        assertThat(realProvisioner.exists(SOURCE_ID)).isFalse();
        // Unknown state: keep the old behaviour (use the UUID) rather than create a duplicate patient.
        assertThat(realProvisioner.exists(failing)).isTrue();
        assertThat(realProvisioner.exists(null)).isFalse();
    }

    @Test
    void the_referral_flow_uses_an_existing_openmrs_uuid_as_it_is() {
        PatientProvisioner provisioner = mock(PatientProvisioner.class);
        when(provisioner.exists(KNOWN)).thenReturn(true);

        String uuid = visitManager(provisioner).resolvePatientUuid(serviceRequestFor(KNOWN));

        assertThat(uuid).isEqualTo(KNOWN);
        verify(provisioner, never()).lookup(anyString());
        verify(provisioner, never()).lookupOrCreate(anyString(), any());
    }

    @Test
    void the_referral_flow_finds_a_source_uuid_by_identifier() {
        PatientProvisioner provisioner = mock(PatientProvisioner.class);
        when(provisioner.exists(SOURCE_ID)).thenReturn(false);
        when(provisioner.lookup(SOURCE_ID)).thenReturn("openmrs-uuid-1");

        assertThat(visitManager(provisioner).resolvePatientUuid(serviceRequestFor(SOURCE_ID)))
                .isEqualTo("openmrs-uuid-1");
        verify(provisioner, never()).lookupOrCreate(anyString(), any());
    }

    @Test
    void the_referral_flow_provisions_a_source_uuid_that_openmrs_does_not_know() {
        PatientProvisioner provisioner = mock(PatientProvisioner.class);
        when(provisioner.exists(SOURCE_ID)).thenReturn(false);
        when(provisioner.lookup(SOURCE_ID)).thenReturn(null);
        when(provisioner.lookupOrCreate(eq(SOURCE_ID), any())).thenReturn("provisioned-uuid");

        assertThat(visitManager(provisioner).resolvePatientUuid(serviceRequestFor(SOURCE_ID)))
                .isEqualTo("provisioned-uuid");
    }

    private static VisitManager visitManager(PatientProvisioner provisioner) {
        return new VisitManager(null, new DiscoveredConfig(), new ReferralProperties(), provisioner);
    }

    private static ObjectNode serviceRequestFor(String patientId) {
        return (ObjectNode) JsonMapper.builder().build().readTree(
                "{\"resourceType\":\"ServiceRequest\",\"subject\":{\"reference\":\"Patient/" + patientId + "\"}}");
    }
}
