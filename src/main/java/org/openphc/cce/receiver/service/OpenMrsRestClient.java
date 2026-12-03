package org.openphc.cce.receiver.service;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.openphc.cce.receiver.model.RoutingResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatusCode;
import org.springframework.resilience.annotation.Retryable;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

@Component
public class OpenMrsRestClient {

    private static final Logger log = LoggerFactory.getLogger(OpenMrsRestClient.class);
    private final RestClient restClient;
    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    public OpenMrsRestClient(@Qualifier("openmrsRestClient") RestClient restClient) {
        this.restClient = restClient;
    }

    @Retryable(includes = HttpServerErrorException.class,
            maxRetries = 2,           // 3 calls in total
            delay = 1000, multiplier = 2,
            maxDelay = 30000)         // the wait cap spring-retry used; waits here are 1 s and 2 s
    public RoutingResult create(String endpoint, String payload, String resourceType) {
        try {
            log.debug("POST {} - payload length: {}", endpoint, payload.length());

            String response = restClient.post()
                    .uri(endpoint)
                    .body(payload)
                    .retrieve()
                    .body(String.class);

            JsonNode root = objectMapper.readTree(response);
            String uuid = root.path("uuid").asString(null);

            log.info("Created {} via REST {}: {}", resourceType, endpoint, uuid);
            return RoutingResult.success(resourceType, uuid, "REST:" + endpoint, 201, response);
        } catch (HttpServerErrorException e) {
            log.warn("Server error on POST {}: {} - retrying", endpoint, e.getStatusCode());
            throw e;
        } catch (HttpClientErrorException e) {
            log.warn("Client error on POST {} to {}: {} - {}", resourceType, endpoint,
                    e.getStatusCode(), e.getResponseBodyAsString());
            return clientErrorResult(resourceType, endpoint, e);
        } catch (Exception e) {
            // Network / serialization / unexpected error — surface as 502 (Bad Gateway, retryable).
            log.error("Failed to POST {} to {}: {}", resourceType, endpoint, e.getMessage());
            return RoutingResult.failure(resourceType, "REST:" + endpoint, 502, e.getMessage());
        }
    }

    @Retryable(includes = HttpServerErrorException.class,
            maxRetries = 2,           // 3 calls in total
            delay = 1000, multiplier = 2,
            maxDelay = 30000)         // the wait cap spring-retry used; waits here are 1 s and 2 s
    public RoutingResult update(String endpoint, String uuid, String payload, String resourceType) {
        try {
            log.debug("PUT {}/{} - payload length: {}", endpoint, uuid, payload.length());

            String response = restClient.put()
                    .uri("{endpoint}/{uuid}", endpoint, uuid)
                    .body(payload)
                    .retrieve()
                    .body(String.class);

            log.info("Updated {} via REST {}/{}", resourceType, endpoint, uuid);
            return RoutingResult.updated(resourceType, uuid, "REST:" + endpoint, 200, response);
        } catch (HttpServerErrorException e) {
            log.warn("Server error on PUT {}/{}: {} - retrying", endpoint, uuid, e.getStatusCode());
            throw e;
        } catch (HttpClientErrorException e) {
            log.warn("Client error on PUT {} at {}/{}: {} - {}", resourceType, endpoint, uuid,
                    e.getStatusCode(), e.getResponseBodyAsString());
            return clientErrorResult(resourceType, endpoint, e);
        } catch (Exception e) {
            log.error("Failed to PUT {} at {}/{}: {}", resourceType, endpoint, uuid, e.getMessage());
            return RoutingResult.failure(resourceType, "REST:" + endpoint, 502, e.getMessage());
        }
    }

    /**
     * The failed result for a 4xx answer to a create or update.
     *
     * <ul>
     *   <li>OpenMRS answered "no" (e.g. 400 or 409 validation): its status is kept. That can never
     *       succeed, so the delivery is answered 422.</li>
     *   <li>OpenMRS could not answer (401 / 403: our credentials or token failed; 408; 429): 503,
     *       so the caller retries the delivery. The same rule as for lookups, see
     *       {@link OpenMrsFailures}.</li>
     * </ul>
     */
    private static RoutingResult clientErrorResult(String resourceType, String endpoint, HttpClientErrorException e) {
        if (OpenMrsFailures.isTemporary(e)) {
            return RoutingResult.failure(resourceType, "REST:" + endpoint, 503,
                    "OpenMRS could not answer (HTTP " + e.getStatusCode().value() + "): " + e.getResponseBodyAsString());
        }
        return RoutingResult.failure(resourceType, "REST:" + endpoint,
                e.getStatusCode().value(), e.getResponseBodyAsString());
    }

    public boolean exists(String endpoint, String uuid) {
        try {
            restClient.get()
                    .uri("{endpoint}/{uuid}", endpoint, uuid)
                    .retrieve()
                    .body(String.class);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Returns the UUID of a non-voided order of the patient carrying {@code accessionNumber},
     * or {@code null} if there is none (or the search fails — the caller then creates the order).
     */
    public String findOrderByAccessionNumber(String patientUuid, String accessionNumber) {
        try {
            String response = restClient.get()
                    .uri("/order?patient={uuid}&v=custom:(uuid,accessionNumber,voided)", patientUuid)
                    .retrieve()
                    .body(String.class);

            JsonNode results = objectMapper.readTree(response).path("results");
            if (results.isArray()) {
                for (JsonNode order : results) {
                    if (accessionNumber.equals(order.path("accessionNumber").asString(null))
                            && !order.path("voided").asBoolean(false)) {
                        return order.path("uuid").asString(null);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Order search by accession number failed for patient {}: {}", patientUuid, e.getMessage());
        }
        return null;
    }

    public String searchByIdentifier(String endpoint, String identifier) {
        try {
            String response = restClient.get()
                    .uri("{endpoint}?identifier={id}&v=default", endpoint, identifier)
                    .retrieve()
                    .body(String.class);

            JsonNode root = objectMapper.readTree(response);
            JsonNode results = root.path("results");
            if (results.isArray() && !results.isEmpty()) {
                return results.get(0).path("uuid").asString(null);
            }
        } catch (Exception e) {
            log.debug("Identifier search failed: {}", e.getMessage());
        }
        return null;
    }
}
