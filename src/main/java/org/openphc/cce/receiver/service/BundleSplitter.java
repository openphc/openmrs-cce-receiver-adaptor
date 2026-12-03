package org.openphc.cce.receiver.service;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.openphc.cce.receiver.exception.FhirParsingException;
import org.openphc.cce.receiver.model.ResourceEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
public class BundleSplitter {

    private static final Logger log = LoggerFactory.getLogger(BundleSplitter.class);
    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    public List<ResourceEntry> split(String payload) {
        try {
            JsonNode root = objectMapper.readTree(payload);
            // A payload that is valid JSON but no FHIR resource can never be delivered, however
            // often it is retried: refuse it as a parsing error (400), not a routing failure.
            if (root == null || !root.isObject()) {
                throw new FhirParsingException("Payload is not a FHIR resource: expected a JSON object");
            }
            String resourceType = root.path("resourceType").asString("");
            if (resourceType.isBlank()) {
                throw new FhirParsingException("Payload is not a FHIR resource: 'resourceType' is missing");
            }

            if ("Bundle".equals(resourceType)) {
                return splitBundle(root);
            } else {
                return List.of(wrapStandalone(root, payload));
            }
        } catch (JacksonException e) {
            throw new FhirParsingException("Failed to parse payload as JSON: " + e.getMessage(), e);
        }
    }

    private List<ResourceEntry> splitBundle(JsonNode bundle) {
        List<ResourceEntry> entries = new ArrayList<>();
        JsonNode entryArray = bundle.path("entry");

        if (!entryArray.isArray() || entryArray.isEmpty()) {
            log.warn("Bundle has no entries");
            return entries;
        }

        for (JsonNode entry : entryArray) {
            JsonNode resource = entry.path("resource");
            if (resource.isMissingNode()) {
                log.warn("Bundle entry missing 'resource' field, skipping");
                continue;
            }

            String type = resource.path("resourceType").asString("");
            String fullUrl = entry.path("fullUrl").asString(null);
            String method = entry.path("request").path("method").asString("POST");
            String resourceJson = resource.toString();

            entries.add(new ResourceEntry(type, resourceJson, method, fullUrl));
        }

        log.info("Split Bundle into {} resource entries", entries.size());
        return entries;
    }

    private ResourceEntry wrapStandalone(JsonNode root, String originalJson) {
        String type = root.path("resourceType").asString("");
        return new ResourceEntry(type, originalJson, "POST", null);
    }
}
