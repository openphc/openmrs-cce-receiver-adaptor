package org.openphc.cce.receiver.service;

import org.openphc.cce.receiver.config.PatientLookupProperties;
import org.openphc.cce.receiver.config.SpiceProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Finds an unknown patient's demographics in the FHIR servers of the systems that send referrals, so the placeholder
 * OpenMRS patient gets the real name, gender and birth date instead of generated ones. The sources
 * ({@code patient.lookup.sources}, then the older {@code spice.fhir.*} source) are tried in order; the first that
 * returns the patient wins. A source that declares {@code inbound-systems} is skipped for a subject whose identifier
 * has another system.
 */
@Component
@EnableConfigurationProperties({PatientLookupProperties.class, SpiceProperties.class})
public class PatientDemographicsLookup {

    private static final Logger log = LoggerFactory.getLogger(PatientDemographicsLookup.class);

    private final List<FhirPatientSource> sources;

    public PatientDemographicsLookup(PatientLookupProperties lookup, SpiceProperties spice) {
        List<FhirPatientSource> list = new ArrayList<>();
        for (PatientLookupProperties.Source source : lookup.sources()) {
            if (source.configured()) list.add(new FhirPatientSource(source));
        }
        if (spice.enabled() && spice.baseUrl() != null && !spice.baseUrl().isBlank()) {
            list.add(new FhirPatientSource(new PatientLookupProperties.Source("spice", spice.baseUrl(), spice.token(),
                    spice.lookupResource(), spice.identifierSystem(), List.of(),
                    Map.of("client", spice.client()), spice.timeout())));
        }
        this.sources = List.copyOf(list);
        log.info("Patient demographics lookup sources: {}",
                sources.isEmpty() ? "none" : sources.stream().map(FhirPatientSource::name).toList());
    }

    public boolean isEnabled() {
        return !sources.isEmpty();
    }

    /** The first source's demographics for the identifier, or null when no source has the patient. */
    public Found fetchByIdentifier(String identifierValue, String inboundSystem) {
        if (identifierValue == null || identifierValue.isBlank()) return null;
        for (FhirPatientSource source : sources) {
            if (!source.accepts(inboundSystem)) continue;
            Demographics demographics = source.fetch(identifierValue);
            if (demographics != null) return new Found(source.name(), demographics);
        }
        return null;
    }

    public record Demographics(String givenName, String familyName, String gender, String birthDate) {}

    /** Demographics and the source that had them. */
    public record Found(String source, Demographics demographics) {}
}
