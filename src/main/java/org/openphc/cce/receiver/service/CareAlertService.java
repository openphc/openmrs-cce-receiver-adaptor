package org.openphc.cce.receiver.service;

import tools.jackson.databind.JsonNode;
import org.openphc.cce.receiver.service.OpenMrsNotificationClient.NotificationPayload;
import org.openphc.cce.receiver.service.OpenMrsNotificationClient.Result;
import org.openphc.cce.receiver.service.OpenMrsNotificationClient.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;

/**
 * Turns a CCE care alert (the FHIR {@code CommunicationRequest} or {@code Task} the intelligence
 * service built) into an OpenMRS notification, through the same {@code /alert} endpoint and to the
 * same recipients as "New referral received".
 *
 * <p>Used by {@link CommunicationRequestHandler} for a {@code CommunicationRequest} posted to
 * {@code /api/v1/openmrs/fhir}; kept apart from it so any other inbound alert channel can reuse it.
 *
 * <ul>
 *   <li>title — the alert text: {@code payload[0].contentString}, or {@code Task.description}</li>
 *   <li>body — the patient, the step status, the SLA status, the protocol step and the action</li>
 *   <li>link — the patient's chart, when the patient is known in OpenMRS</li>
 *   <li>severity — from CCE's level: LOW → INFO, MEDIUM / HIGH → WARNING, CRITICAL → CRITICAL
 *       (OpenMRS notification levels)</li>
 * </ul>
 */
@Service
public class CareAlertService {

    public static final String NOTIFICATION_TYPE = "CCE_ALERT";
    public static final String DELIVERY_ID_SYSTEM = "http://openphc.org/fhir/intelligence-delivery-id";
    public static final String SEVERITY_EXTENSION = "cce-severity";
    public static final String STEP_STATUS_EXTENSION = "cce-step-status";
    public static final String SLA_STATUS_EXTENSION = "cce-sla-status";
    public static final String PROTOCOL_STEP_EXTENSION = "cce-protocol-step-id";
    public static final String ACTION_EXTENSION = "cce-intelligence-action-id";
    private static final int MAX_TITLE = 120;

    private static final Logger LOG = LoggerFactory.getLogger(CareAlertService.class);

    private final OpenMrsNotificationClient notifications;
    private final RecipientResolver recipients;

    public CareAlertService(OpenMrsNotificationClient notifications, RecipientResolver recipients) {
        this.notifications = notifications;
        this.recipients = recipients;
    }

    /**
     * One care alert.
     *
     * @param patientLabel how the body names the patient, e.g. {@code "national-id 0123"}
     * @param patientUuid  the OpenMRS patient, or null when OpenMRS does not know the patient
     * @param cceSeverity  CCE's level (LOW, MEDIUM, HIGH, CRITICAL, any case), or empty
     * @param stepStatus   the step's status, or empty
     * @param slaStatus    the SLA status, or empty
     * @param resource     the FHIR {@code CommunicationRequest} or {@code Task}
     */
    public record CareAlert(String patientLabel, String patientUuid, String cceSeverity,
                            String stepStatus, String slaStatus, JsonNode resource) {}

    /**
     * Notifies the alert to the resolved recipients. A second alert with the same {@code dedupeKey}
     * within the notification client's TTL is not sent again ({@link Status#DUPLICATE}). Never throws.
     */
    public Result send(CareAlert alert, String dedupeKey) {
        List<String> to = recipients.resolveForReferral(alert.resource());
        if (to.isEmpty()) {
            LOG.info("No notification recipients for CCE alert {}", dedupeKey);
            return new Result(Status.NO_RECIPIENTS, null, 0, null);
        }
        return notifications.notify(payload(alert), to, dedupeKey);
    }

    /** The notification of the alert. */
    public static NotificationPayload payload(CareAlert alert) {
        return new NotificationPayload(
                NOTIFICATION_TYPE,
                severity(alert.cceSeverity()),
                title(alert.resource()),
                body(alert),
                alert.patientUuid() == null ? null : "/openmrs/spa/patient/" + alert.patientUuid() + "/chart");
    }

    /** The alert text from the protocol, cut to fit the notification title. */
    public static String title(JsonNode resource) {
        String text = text(resource.path("payload").path(0), "contentString");
        if (text.isBlank()) {
            text = text(resource, "description");
        }
        if (text.isBlank()) {
            text = "Care coordination alert";
        }
        text = text.replaceAll("\\s+", " ").trim();
        return text.length() > MAX_TITLE ? text.substring(0, MAX_TITLE - 1) + "…" : text;
    }

    /** "Patient national-id 0123 · Step status: not-started · SLA status: overdue · Step: ecg-order · Action: ecg-alert" */
    static String body(CareAlert alert) {
        StringJoiner body = new StringJoiner(" · ");
        body.add("Patient " + alert.patientLabel()
                + (alert.patientUuid() != null ? "" : " (not registered in OpenMRS)"));
        if (alert.stepStatus() != null && !alert.stepStatus().isBlank()) {
            body.add("Step status: " + alert.stepStatus().toLowerCase(Locale.ROOT));
        }
        if (alert.slaStatus() != null && !alert.slaStatus().isBlank()) {
            body.add("SLA status: " + alert.slaStatus().toLowerCase(Locale.ROOT));
        }
        String step = extension(alert.resource(), PROTOCOL_STEP_EXTENSION);
        if (!step.isBlank()) {
            body.add("Step: " + step);
        }
        String action = extension(alert.resource(), ACTION_EXTENSION);
        if (!action.isBlank()) {
            body.add("Action: " + action);
        }
        return body.toString();
    }

    /** CCE severity (LOW, MEDIUM, HIGH, CRITICAL, any case) as an OpenMRS notification severity. */
    public static String severity(String cceSeverity) {
        return switch (cceSeverity == null ? "" : cceSeverity.toUpperCase(Locale.ROOT)) {
            case "CRITICAL" -> "CRITICAL";
            case "MEDIUM", "HIGH" -> "WARNING";
            default -> "INFO";
        };
    }

    /** The value of the resource's delivery id identifier ({@link #DELIVERY_ID_SYSTEM}), or empty. */
    public static String deliveryIdentifier(JsonNode resource) {
        for (JsonNode id : resource.path("identifier")) {
            if (DELIVERY_ID_SYSTEM.equals(text(id, "system")) && !text(id, "value").isBlank()) {
                return text(id, "value");
            }
        }
        return "";
    }

    /** The value of the first extension whose url ends with {@code urlSuffix}, or empty. */
    public static String extension(JsonNode resource, String urlSuffix) {
        for (JsonNode e : resource.path("extension")) {
            if (text(e, "url").endsWith(urlSuffix)) {
                for (String field : new String[]{"valueString", "valueCode", "valueId"}) {
                    if (!text(e, field).isBlank()) {
                        return text(e, field);
                    }
                }
            }
        }
        return "";
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isString() ? value.asString() : "";
    }
}
