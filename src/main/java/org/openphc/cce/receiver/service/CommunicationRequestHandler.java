package org.openphc.cce.receiver.service;

import tools.jackson.databind.JsonNode;
import org.openphc.cce.receiver.model.RoutingResult;
import org.openphc.cce.receiver.service.CareAlertService.CareAlert;
import org.openphc.cce.receiver.service.OpenMrsNotificationClient.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * Writes an inbound FHIR {@code CommunicationRequest} (a CCE care alert) as an OpenMRS alert, the
 * notification the O3 bell shows. OpenMRS has no CommunicationRequest resource, so this is the
 * only OpenMRS form the alert has.
 *
 * <ul>
 *   <li>patient — {@code subject} or {@code recipient[]} identifier with system
 *       {@value #PATIENT_ID_SYSTEM}, else the {@code subject.reference}; looked up, and provisioned
 *       when OpenMRS does not have it, the same way as for orders</li>
 *   <li>text — {@code payload[0].contentString}</li>
 *   <li>severity, step status, SLA status, protocol step, action — the CCE extensions</li>
 * </ul>
 *
 * Idempotent: the delivery id (the {@value CareAlertService#DELIVERY_ID_SYSTEM} identifier, else the
 * {@code X-CCE-Intelligence-Delivery-Id} header, else the resource id) is the notification's dedupe key,
 * so a redelivery is answered {@code duplicate} and no second alert is created.
 */
@Component
public class CommunicationRequestHandler {

    public static final String RESOURCE_TYPE = "CommunicationRequest";
    public static final String PATIENT_ID_SYSTEM = "http://openphc.org/fhir/patient-upid";
    static final String ROUTE = "REST:/alert";
    static final String DEDUPE_PREFIX = "CommunicationRequest:";

    private static final Logger log = LoggerFactory.getLogger(CommunicationRequestHandler.class);
    private static final Pattern UUID = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private final CareAlertService careAlerts;
    private final PatientProvisioner patientProvisioner;

    public CommunicationRequestHandler(CareAlertService careAlerts, PatientProvisioner patientProvisioner) {
        this.careAlerts = careAlerts;
        this.patientProvisioner = patientProvisioner;
    }

    /**
     * Creates the OpenMRS alert of {@code resource}. {@code headerDeliveryId} is the request's
     * {@code X-CCE-Intelligence-Delivery-Id}, or null.
     */
    public RoutingResult handle(JsonNode resource, String headerDeliveryId) {
        String deliveryId = deliveryId(resource, headerDeliveryId);

        PatientRef patient = patient(resource);
        if (patient == null) {
            log.warn("CommunicationRequest {} has no patient (subject/recipient identifier or subject.reference)",
                    deliveryId);
            return RoutingResult.failure(RESOURCE_TYPE, ROUTE, 422,
                    "CommunicationRequest has no patient: no subject or recipient identifier with system "
                            + PATIENT_ID_SYSTEM + " and no subject.reference");
        }

        // A UUID is taken as the OpenMRS patient only when that patient exists (a sending system may use UUIDs as
        // its own patient ids); otherwise the patient is found, or provisioned, by identifier.
        String patientUuid = UUID.matcher(patient.value()).matches() && patientProvisioner.exists(patient.value())
                ? patient.value()
                : patientProvisioner.lookupOrCreate(patient.value(), patient.system());

        CareAlert alert = new CareAlert(
                patient.value(),
                patientUuid,
                CareAlertService.extension(resource, CareAlertService.SEVERITY_EXTENSION),
                CareAlertService.extension(resource, CareAlertService.STEP_STATUS_EXTENSION),
                CareAlertService.extension(resource, CareAlertService.SLA_STATUS_EXTENSION),
                resource);

        Result result = careAlerts.send(alert, deliveryId == null ? null : DEDUPE_PREFIX + deliveryId);
        if (result == null) {
            return RoutingResult.failure(RESOURCE_TYPE, ROUTE, 500, "No result from the notification client");
        }
        log.info("CommunicationRequest {} for patient {} → alert {} ({})",
                deliveryId, patient.value(), result.alertUuid(), result.status());
        return switch (result.status()) {
            case CREATED -> RoutingResult.success(RESOURCE_TYPE, result.alertUuid(), ROUTE, 201, null);
            case DUPLICATE -> RoutingResult.duplicate(RESOURCE_TYPE, result.alertUuid(), ROUTE);
            case DISABLED -> RoutingResult.failure(RESOURCE_TYPE, ROUTE, 422,
                    "OpenMRS notifications are disabled (openmrs.notification.enabled=false)");
            case NO_RECIPIENTS -> RoutingResult.failure(RESOURCE_TYPE, ROUTE, 422,
                    "No OpenMRS user to notify (openmrs.notification.recipients)");
            case FAILED -> RoutingResult.failure(RESOURCE_TYPE, ROUTE, result.httpStatus(), result.error());
        };
    }

    /** The delivery id identifier, else the header, else the resource id; null when none is there. */
    static String deliveryId(JsonNode resource, String headerDeliveryId) {
        String fromIdentifier = CareAlertService.deliveryIdentifier(resource);
        if (!fromIdentifier.isBlank()) return fromIdentifier;
        if (headerDeliveryId != null && !headerDeliveryId.isBlank()) return headerDeliveryId;
        String id = resource.path("id").asString("");
        return id.isBlank() ? null : id;
    }

    /** The patient identifier of the alert, or null. */
    static PatientRef patient(JsonNode resource) {
        PatientRef fromSubject = patientIdentifier(resource.path("subject"));
        if (fromSubject != null) return fromSubject;
        for (JsonNode recipient : resource.path("recipient")) {
            PatientRef fromRecipient = patientIdentifier(recipient);
            if (fromRecipient != null) return fromRecipient;
        }
        String ref = resource.path("subject").path("reference").asString("");
        if (!ref.isBlank()) {
            String tail = ref.substring(ref.lastIndexOf('/') + 1);
            if (!tail.isBlank()) return new PatientRef(tail, null);
        }
        return null;
    }

    private static PatientRef patientIdentifier(JsonNode reference) {
        JsonNode identifier = reference.path("identifier");
        if (PATIENT_ID_SYSTEM.equals(identifier.path("system").asString(""))) {
            String value = identifier.path("value").asString("");
            if (!value.isBlank()) return new PatientRef(value, PATIENT_ID_SYSTEM);
        }
        return null;
    }

    record PatientRef(String value, String system) {}
}
