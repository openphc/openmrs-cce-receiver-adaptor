package org.openphc.cce.receiver.service;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openphc.cce.receiver.config.PatientLookupProperties;
import org.openphc.cce.receiver.config.PatientLookupProperties.Source;
import org.openphc.cce.receiver.config.SpiceProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PatientDemographicsLookupTest {

    private static final String UPID = "http://openphc.org/identifier/upid";
    private static final String NID = "http://example.org/national-id";
    private static final SpiceProperties NO_SPICE = new SpiceProperties(false, null, null, null, null, null, 0);

    private WireMockServer first;
    private WireMockServer second;

    @BeforeEach
    void setUp() {
        first = new WireMockServer(options().dynamicPort());
        second = new WireMockServer(options().dynamicPort());
        first.start();
        second.start();
    }

    @AfterEach
    void tearDown() {
        first.stop();
        second.stop();
    }

    private static String patientBundle(String given, String family, String gender, String birthDate) {
        return "{\"resourceType\":\"Bundle\",\"type\":\"searchset\",\"total\":1,\"entry\":[{\"resource\":"
                + "{\"resourceType\":\"Patient\",\"name\":[{\"family\":\"" + family + "\",\"given\":[\"" + given
                + "\"]}],\"gender\":\"" + gender + "\",\"birthDate\":\"" + birthDate + "\"}}]}";
    }

    private static final String EMPTY = "{\"resourceType\":\"Bundle\",\"type\":\"searchset\",\"total\":0}";

    private static Source source(String name, WireMockServer server, String token, String system, List<String> inbound) {
        return new Source(name, server.baseUrl(), token, null, system, inbound, Map.of(), 0);
    }

    private static PatientDemographicsLookup lookup(Source... sources) {
        return new PatientDemographicsLookup(new PatientLookupProperties(List.of(sources)), NO_SPICE);
    }

    @Test
    void firstSourceWithThePatientWins_withATypedSearchAndTheBearerToken() {
        first.stubFor(get(urlPathEqualTo("/Patient")).willReturn(okJson(EMPTY)));
        second.stubFor(get(urlPathEqualTo("/Patient")).withQueryParam("identifier", equalTo(UPID + "|NID-1"))
                .willReturn(okJson(patientBundle("Ahmed", "Alotaibi", "male", "1974-03-12"))));

        var found = lookup(source("one", first, null, UPID, List.of()), source("two", second, "s3cret", UPID, List.of()))
                .fetchByIdentifier("NID-1", null);

        assertEquals("two", found.source());
        assertEquals(new PatientDemographicsLookup.Demographics("Ahmed", "Alotaibi", "male", "1974-03-12"),
                found.demographics());
        second.verify(getRequestedFor(urlPathEqualTo("/Patient"))
                .withHeader("Authorization", equalTo("Bearer s3cret"))
                .withHeader("Accept", equalTo("application/fhir+json")));
    }

    @Test
    void aFailingSource_isSkipped() {
        first.stubFor(get(urlPathEqualTo("/Patient")).willReturn(serverError()));
        second.stubFor(get(urlPathEqualTo("/Patient")).willReturn(okJson(patientBundle("Noura", "Alshehri", "female", "1980-01-01"))));

        var found = lookup(source("one", first, null, UPID, List.of()), source("two", second, null, UPID, List.of()))
                .fetchByIdentifier("NID-2", null);

        assertEquals("two", found.source());
        assertEquals("Noura", found.demographics().givenName());
    }

    @Test
    void inboundSystems_skipASourceForASubjectWithAnotherSystem_butNotForOneWithoutASystem() {
        first.stubFor(get(urlPathEqualTo("/Patient")).willReturn(okJson(patientBundle("A", "One", "male", "1970-01-01"))));
        second.stubFor(get(urlPathEqualTo("/Patient")).willReturn(okJson(patientBundle("B", "Two", "female", "1971-01-01"))));
        var lookup = lookup(source("one", first, null, UPID, List.of(UPID)), source("two", second, null, NID, List.of()));

        assertEquals("two", lookup.fetchByIdentifier("X", NID).source());
        first.verify(0, getRequestedFor(urlPathEqualTo("/Patient")));
        assertEquals("one", lookup.fetchByIdentifier("X", UPID).source());
        assertEquals("one", lookup.fetchByIdentifier("X", null).source());
    }

    @Test
    void withoutAnIdentifierSystem_theValueIsSentAlone() {
        first.stubFor(get(urlPathEqualTo("/Patient")).withQueryParam("identifier", equalTo("NID-3"))
                .willReturn(okJson(patientBundle("C", "Three", "male", "1972-01-01"))));

        assertEquals("C", lookup(source("one", first, null, null, List.of())).fetchByIdentifier("NID-3", null)
                .demographics().givenName());
    }

    @Test
    void noSourceHasThePatient_isNull() {
        first.stubFor(get(urlPathEqualTo("/Patient")).willReturn(okJson(EMPTY)));

        assertNull(lookup(source("one", first, null, UPID, List.of())).fetchByIdentifier("NID-4", null));
    }

    @Test
    void theSpiceSettings_addASourceAfterTheListedOnes_withItsResourceAndClientHeader() {
        first.stubFor(get(urlPathEqualTo("/Patient")).willReturn(okJson(EMPTY)));
        second.stubFor(get(urlPathEqualTo("/RelatedPerson")).withQueryParam("identifier", equalTo(NID + "|NID-5"))
                .willReturn(okJson("{\"resourceType\":\"Bundle\",\"entry\":[{\"resource\":{\"resourceType\":\"RelatedPerson\","
                        + "\"name\":[{\"text\":\"Fatima Al Harbi\"}],\"gender\":\"female\"}}]}")));
        var spice = new SpiceProperties(true, second.baseUrl(), "tok", null, null, NID, 0);

        var found = new PatientDemographicsLookup(
                new PatientLookupProperties(List.of(source("one", first, null, UPID, List.of()))), spice)
                .fetchByIdentifier("NID-5", null);

        assertEquals("spice", found.source());
        assertEquals("Fatima", found.demographics().givenName());
        assertEquals("Al Harbi", found.demographics().familyName());
        second.verify(getRequestedFor(urlPathEqualTo("/RelatedPerson")).withHeader("client", equalTo("job")));
    }

    @Test
    void noSourcesConfigured_isDisabled() {
        assertFalse(lookup().isEnabled());
        assertTrue(lookup(source("one", first, null, null, List.of())).isEnabled());
        assertFalse(lookup(new Source("blank", " ", null, null, null, null, null, 0)).isEnabled());
    }

    @Test
    void sourcesBindFromEnvironmentVariables() {
        var env = new StandardEnvironment();
        env.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of(
                "PATIENT_LOOKUP_SOURCES_0_NAME", "registry",
                "PATIENT_LOOKUP_SOURCES_0_BASEURL", "http://openhim:5001/registry/fhir",
                "PATIENT_LOOKUP_SOURCES_0_TOKEN", "t0",
                "PATIENT_LOOKUP_SOURCES_0_IDENTIFIERSYSTEM", UPID,
                "PATIENT_LOOKUP_SOURCES_0_INBOUNDSYSTEMS", UPID + "," + NID,
                "PATIENT_LOOKUP_SOURCES_0_HEADERS_CLIENT", "receiver",
                "PATIENT_LOOKUP_SOURCES_1_BASEURL", "http://other/fhir",
                "PATIENT_LOOKUP_SOURCES_1_LOOKUPRESOURCE", "RelatedPerson",
                "PATIENT_LOOKUP_SOURCES_1_TIMEOUT", "5000")));

        PatientLookupProperties props = new Binder(ConfigurationPropertySources.get(env))
                .bind("patient.lookup", PatientLookupProperties.class).get();

        assertEquals(2, props.sources().size());
        Source s0 = props.sources().get(0);
        assertEquals("registry", s0.name());
        assertEquals("http://openhim:5001/registry/fhir", s0.baseUrl());
        assertEquals("t0", s0.token());
        assertEquals(UPID, s0.identifierSystem());
        assertEquals("Patient", s0.lookupResource());
        assertEquals(List.of(UPID, NID), s0.inboundSystems());
        assertEquals(30000, s0.timeout());
        assertEquals(Map.of("client", "receiver"), s0.headers());
        Source s1 = props.sources().get(1);
        assertEquals("http://other/fhir", s1.name());
        assertEquals("RelatedPerson", s1.lookupResource());
        assertEquals(5000, s1.timeout());
    }
}
