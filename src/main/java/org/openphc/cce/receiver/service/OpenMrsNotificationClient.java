package org.openphc.cce.receiver.service;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.openphc.cce.receiver.config.NotificationProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fire-and-forget client that pushes a single notification (OpenMRS alert) to
 * the {@code /alert} REST endpoint. Failures are logged and swallowed — a
 * missed notification must NEVER fail the referral order create.
 *
 * <p>See {@code docs/openmrs-notification-integration.md} for the contract.
 */
@Service
public class OpenMrsNotificationClient {

    private static final Logger log = LoggerFactory.getLogger(OpenMrsNotificationClient.class);

    /** Hard server-side DB column limit on {@code notification_alert.text}. */
    private static final int TEXT_COLUMN_LIMIT = 512;

    /** OpenMRS REST AlertResource requires this exact ISO8601 "Long" form (millis + numeric offset). */
    private static final DateTimeFormatter OPENMRS_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.ROOT);

    private final RestClient restClient;
    private final NotificationProperties props;
    private final ObjectMapper om = JsonMapper.builder().build();

    /** (sourceKey -> alert sent) memo for short-window dedupe across retries. */
    private final ConcurrentHashMap<String, Sent> dedupe = new ConcurrentHashMap<>();

    public OpenMrsNotificationClient(@Qualifier("openmrsRestClient") RestClient restClient,
                                     NotificationProperties props) {
        this.restClient = restClient;
        this.props = props;
    }

    /**
     * Pushes an alert. Caller-supplied {@code dedupeKey} (e.g. ServiceRequest id)
     * suppresses duplicate fires within the configured TTL window.
     *
     * <p>Never throws. The returned {@link Result} says what happened; fire-and-forget
     * callers may ignore it.
     */
    public Result notify(NotificationPayload payload,
                         List<String> recipientUserUuids,
                         String dedupeKey) {
        if (!props.isEnabled()) {
            log.debug("Notifications disabled — skipping (title='{}')", payload.title());
            return Result.of(Status.DISABLED);
        }
        if (recipientUserUuids == null || recipientUserUuids.isEmpty()) {
            log.info("Skipping notify — no recipients resolved (title='{}')", payload.title());
            return Result.of(Status.NO_RECIPIENTS);
        }
        if (dedupeKey != null && !dedupeKey.isBlank()) {
            Sent earlier = sentWithinTtl(dedupeKey);
            if (earlier != null) {
                log.debug("Skipping notify — duplicate within TTL (key='{}', title='{}')",
                        dedupeKey, payload.title());
                return new Result(Status.DUPLICATE, earlier.alertUuid(), 200, null);
            }
        }

        try {
            String text = buildText(payload);

            ObjectNode body = om.createObjectNode();
            body.put("text", text);
            body.put("satisfiedByAny", false);
            body.put("alertRead", false);
            body.put("dateToExpire",
                    OPENMRS_DATE_FMT.withZone(ZoneOffset.UTC)
                            .format(Instant.now().plus(props.getExpireHours(), ChronoUnit.HOURS)));
            var recipients = body.putArray("recipients");
            recipientUserUuids.forEach(uuid -> recipients.addObject().put("recipient", uuid));

            String response = restClient.post()
                    .uri("/alert")
                    .body(body.toString())
                    .retrieve()
                    .body(String.class);

            String alertUuid = null;
            try {
                JsonNode root = om.readTree(response == null ? "{}" : response);
                alertUuid = root.path("uuid").asString(null);
            } catch (Exception ignored) {
                // best-effort — uuid is informational only
            }

            if (dedupeKey != null && !dedupeKey.isBlank()) {
                dedupe.put(dedupeKey, new Sent(System.currentTimeMillis(), alertUuid));
            }
            log.info("Pushed alert title='{}' to {} recipient(s) uuid={}",
                    payload.title(), recipientUserUuids.size(), alertUuid);
            return new Result(Status.CREATED, alertUuid, 201, null);
        } catch (RestClientResponseException e) {
            log.warn("Failed to push alert title='{}': {}", payload.title(), e.toString());
            return new Result(Status.FAILED, null, e.getStatusCode().value(), e.toString());
        } catch (Exception e) {
            // No HTTP status: a transport failure (timeout, refused connection) or a local error.
            log.warn("Failed to push alert title='{}': {}", payload.title(), e.toString());
            return new Result(Status.FAILED, null, 0, e.toString());
        }
    }

    /** The alert sent earlier under {@code key} within the TTL window, or null. */
    private Sent sentWithinTtl(String key) {
        long ttlMs = Math.max(1, props.getDedupe().getTtlHours()) * 3600_000L;
        long now = System.currentTimeMillis();
        // Best-effort cleanup of stale entries.
        dedupe.entrySet().removeIf(e -> (now - e.getValue().at()) > ttlMs);
        Sent last = dedupe.get(key);
        return last != null && (now - last.at()) < ttlMs ? last : null;
    }

    private String buildText(NotificationPayload p) {
        ObjectNode n = om.createObjectNode();
        n.put("v", 1);
        if (p.type() != null)     n.put("type", p.type());
        if (p.severity() != null) n.put("severity", p.severity());
        n.put("title", p.title());
        if (p.body() != null)     n.put("body", p.body());
        if (p.link() != null)     n.put("link", p.link());

        String s = n.toString();
        if (s.length() > TEXT_COLUMN_LIMIT) {
            int over = s.length() - TEXT_COLUMN_LIMIT;
            String original = p.body() == null ? "" : p.body();
            // Truncate body only — preserve routing & semantics. Reserve 1 char for the ellipsis.
            int keep = Math.max(0, original.length() - over - 1);
            String trimmed = original.substring(0, keep);
            n.put("body", trimmed.isEmpty() ? "" : trimmed + "…");
            s = n.toString();
            if (s.length() > TEXT_COLUMN_LIMIT) {
                // Title/link alone overflow the column — caller bug.
                throw new IllegalStateException(
                        "Notification payload exceeds " + TEXT_COLUMN_LIMIT + " chars after body truncation: " + s.length());
            }
        }
        return s;
    }

    /** What {@link #notify} did. */
    public enum Status {
        /** The alert was created in OpenMRS. */
        CREATED,
        /** An alert with the same dedupe key was already sent within the TTL window; nothing was sent. */
        DUPLICATE,
        /** Notifications are switched off ({@code openmrs.notification.enabled=false}). */
        DISABLED,
        /** No recipient was given. */
        NO_RECIPIENTS,
        /** OpenMRS refused the alert or could not be reached. */
        FAILED
    }

    /**
     * The outcome of {@link #notify}: the alert uuid (when created, or when known for a duplicate), and
     * for a failure the HTTP status of OpenMRS (0 when there was no response) and the error.
     */
    public record Result(Status status, String alertUuid, int httpStatus, String error) {
        static Result of(Status status) {
            return new Result(status, null, 0, null);
        }
    }

    private record Sent(long at, String alertUuid) {}

    public record NotificationPayload(
            String type,
            String severity,   // INFO | WARNING | CRITICAL
            String title,
            String body,
            String link
    ) {}
}
