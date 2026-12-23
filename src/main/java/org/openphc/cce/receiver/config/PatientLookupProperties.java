package org.openphc.cce.receiver.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;
import java.util.Map;

/**
 * FHIR servers to ask for an unknown patient's demographics before a placeholder patient is created, tried in
 * order until one answers. Each is searched with {@code GET {base-url}/{lookup-resource}?identifier=[system|]value}.
 *
 * <p>Set through environment variables, one index per source, e.g.
 * {@code PATIENT_LOOKUP_SOURCES_0_NAME}, {@code PATIENT_LOOKUP_SOURCES_0_BASEURL},
 * {@code PATIENT_LOOKUP_SOURCES_0_TOKEN}, {@code PATIENT_LOOKUP_SOURCES_0_IDENTIFIERSYSTEM},
 * {@code PATIENT_LOOKUP_SOURCES_0_INBOUNDSYSTEMS} (comma-separated), {@code PATIENT_LOOKUP_SOURCES_0_HEADERS_<NAME>}.
 * The older {@code spice.fhir.*} settings ({@link SpiceProperties}) still work and add one more source after these.
 */
@ConfigurationProperties(prefix = "patient.lookup")
public record PatientLookupProperties(List<Source> sources) {

    public PatientLookupProperties {
        sources = sources == null ? List.of() : List.copyOf(sources);
    }

    /**
     * One FHIR server.
     *
     * @param name             shown in the logs; defaults to the base URL
     * @param baseUrl          FHIR base URL; a source without one is ignored
     * @param token            bearer token, sent when set
     * @param lookupResource   resource type searched by identifier (default {@code Patient})
     * @param identifierSystem identifier system sent as {@code system|value}; blank sends the value alone
     * @param inboundSystems   identifier systems of inbound subjects this source knows; when set, a subject with
     *                         another system skips this source. A subject without a system tries every source.
     * @param headers          extra request headers
     * @param timeout          connect and read timeout in milliseconds (default 30000)
     */
    public record Source(String name, String baseUrl, String token, String lookupResource, String identifierSystem,
                         List<String> inboundSystems, Map<String, String> headers, int timeout) {

        public Source {
            if (lookupResource == null || lookupResource.isBlank()) lookupResource = "Patient";
            if (name == null || name.isBlank()) name = baseUrl;
            inboundSystems = inboundSystems == null ? List.of() : List.copyOf(inboundSystems);
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            if (timeout <= 0) timeout = 30000;
        }

        public boolean configured() {
            return baseUrl != null && !baseUrl.isBlank();
        }
    }
}
