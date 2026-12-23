package org.openphc.cce.receiver.service;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.openphc.cce.receiver.config.PatientLookupProperties.Source;
import org.openphc.cce.receiver.service.PatientDemographicsLookup.Demographics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.util.Iterator;

/**
 * One FHIR server asked for a patient's demographics by identifier:
 * {@code GET {base-url}/{lookup-resource}?identifier=[system|]value}, with the source's bearer token and headers.
 * The first resource of the configured type in the answer (a searchset Bundle, or the resource itself) gives the
 * name, gender and birth date.
 */
class FhirPatientSource {

    private static final Logger log = LoggerFactory.getLogger(FhirPatientSource.class);

    private final Source source;
    private final RestClient client;
    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    FhirPatientSource(Source source) {
        this.source = source;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(source.timeout());
        factory.setReadTimeout(source.timeout());
        this.client = RestClient.builder()
                .baseUrl(source.baseUrl())
                .requestFactory(factory)
                .defaultHeader("Accept", "application/fhir+json")
                .defaultHeaders(h -> source.headers().forEach(h::set))
                .build();
    }

    String name() {
        return source.name();
    }

    /** Whether a subject with this identifier system may be looked up here (no system: every source). */
    boolean accepts(String inboundSystem) {
        return inboundSystem == null || inboundSystem.isBlank() || source.inboundSystems().isEmpty()
                || source.inboundSystems().contains(inboundSystem);
    }

    /** The demographics this source holds for the identifier, or null (nothing found, or the call failed). */
    Demographics fetch(String identifierValue) {
        try {
            String body = search(identifierValue);
            if (body == null) return null;
            JsonNode resource = pickResource(objectMapper.readTree(body));
            if (resource == null) {
                log.info("{} returned no {} for identifier '{}'", source.name(), source.lookupResource(), identifierValue);
                return null;
            }
            return toDemographics(resource);
        } catch (Exception e) {
            log.warn("Failed to fetch {} for identifier '{}' from {}: {}",
                    source.lookupResource(), identifierValue, source.name(), e.getMessage());
            return null;
        }
    }

    private String search(String identifierValue) {
        // A typed search (system|value) when a system is configured, so a patient-id, village-id, etc. that happens
        // to share the value is not matched.
        String identifierParam = (source.identifierSystem() != null && !source.identifierSystem().isBlank())
                ? source.identifierSystem() + "|" + identifierValue
                : identifierValue;
        String token = source.token();
        return client.get()
                .uri(uri -> uri.path("/" + source.lookupResource())
                        .queryParam("identifier", identifierParam)
                        .build())
                .headers(h -> {
                    if (token != null && !token.isBlank()) h.setBearerAuth(token);
                })
                .retrieve()
                .body(String.class);
    }

    private JsonNode pickResource(JsonNode bundle) {
        if (bundle == null || bundle.isMissingNode() || bundle.isNull()) return null;
        String wanted = source.lookupResource();
        if (wanted.equals(bundle.path("resourceType").asString(""))) return bundle;
        JsonNode entries = bundle.path("entry");
        if (entries.isArray() && !entries.isEmpty()) {
            for (Iterator<JsonNode> it = entries.values().iterator(); it.hasNext(); ) {
                JsonNode resource = it.next().path("resource");
                if (wanted.equals(resource.path("resourceType").asString(""))) return resource;
            }
        }
        return null;
    }

    private static Demographics toDemographics(JsonNode patient) {
        String given = null;
        String family = null;
        JsonNode names = patient.path("name");
        if (names.isArray() && !names.isEmpty()) {
            JsonNode name = names.get(0);
            JsonNode givenArr = name.path("given");
            if (givenArr.isArray() && !givenArr.isEmpty()) {
                given = givenArr.get(0).asString(null);
            }
            family = name.path("family").asString(null);
            String text = name.path("text").asString(null);
            // Some servers (SPICE) only populate name.text: split it into given/family so the placeholder OpenMRS
            // patient gets a sensible first name.
            if (text != null && !text.isBlank()) {
                if (given == null || given.isBlank()) {
                    int sp = text.indexOf(' ');
                    given = sp > 0 ? text.substring(0, sp) : text;
                }
                if (family == null || family.isBlank()) {
                    int sp = text.indexOf(' ');
                    family = sp > 0 ? text.substring(sp + 1).trim() : text;
                }
            }
        }
        String gender = patient.path("gender").asString(null);
        String birthDate = patient.path("birthDate").asString(null);
        return new Demographics(given, family, gender, birthDate);
    }
}
