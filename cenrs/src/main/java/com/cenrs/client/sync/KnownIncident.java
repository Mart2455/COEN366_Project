package com.cenrs.client.sync;

import com.cenrs.contract.AlertCategory;
import com.cenrs.contract.CampusLocation;
import com.cenrs.contract.IncidentStatus;
import com.cenrs.contract.Severity;
import com.cenrs.protocol.ControlMessage;
import com.cenrs.protocol.MessageType;
import com.cenrs.protocol.ProtocolException;

import java.util.Objects;

/** What a client knows about one incident (one ACTIVE_ALERT record). */
public record KnownIncident(
        String incidentId,
        long version,
        AlertCategory category,
        CampusLocation location,
        Severity severity,
        IncidentStatus status,
        String title,
        String description,
        String attachment) {
    public KnownIncident {
        Objects.requireNonNull(incidentId, "incident ID cannot be null");
        Objects.requireNonNull(category, "category cannot be null");
        Objects.requireNonNull(location, "location cannot be null");
        Objects.requireNonNull(severity, "severity cannot be null");
        Objects.requireNonNull(status, "status cannot be null");
        Objects.requireNonNull(title, "title cannot be null");
        Objects.requireNonNull(description, "description cannot be null");
        Objects.requireNonNull(attachment, "attachment cannot be null");

        if (version < 1) {
            throw new IllegalArgumentException("version must be positive");
        }
    }

    /**
     * Builds it from
     * ACTIVE_ALERT|ID|Version|Category|Location|Severity|Status|Title|Description|Attachment
     */
    public static KnownIncident fromActiveAlert(ControlMessage record)
            throws ProtocolException {

        if (record.type() != MessageType.ACTIVE_ALERT) {
            throw new ProtocolException(
                    "Expected ACTIVE_ALERT but received " + record.type().wireName());
        }

        try {
            return new KnownIncident(
                    record.field(0),
                    Long.parseLong(record.field(1)),
                    AlertCategory.valueOf(record.field(2)),
                    CampusLocation.valueOf(record.field(3)),
                    Severity.valueOf(record.field(4)),
                    IncidentStatus.valueOf(record.field(5)),
                    record.field(6),
                    record.field(7),
                    record.field(8));
        } catch (IllegalArgumentException exception) {
            throw new ProtocolException(
                    "Invalid ACTIVE_ALERT record: " + exception.getMessage());
        }
    }

    // Issue #25: convert a live UDP alert into an incident the client can store.
    public static KnownIncident fromAlert(ControlMessage alert) throws ProtocolException {
        if (alert.type() != MessageType.ALERT || alert.fields().size() != 9) {
            throw new ProtocolException("Expected an ALERT with 9 fields");
        }

        try {
            // Field 0 is the request number, so the incident ID starts at field 1.
            return new KnownIncident(
                    alert.field(1),
                    Long.parseLong(alert.field(2)),
                    AlertCategory.valueOf(alert.field(3)),
                    CampusLocation.valueOf(alert.field(4)),
                    Severity.valueOf(alert.field(5)),
                    IncidentStatus.ACTIVE,
                    alert.field(6),
                    alert.field(7),
                    alert.field(8));
        } catch (IllegalArgumentException exception) {
            throw new ProtocolException("Invalid ALERT: " + exception.getMessage());
        }
    }

    public KnownIncident closed(long closedVersion) {
        return new KnownIncident(
                incidentId, closedVersion, category, location, severity,
                IncidentStatus.CLOSED, title, description, attachment);
    }

    //Applies a live ALERT_UPDATE while preserving fixed incident metadata. 
    public KnownIncident updatedFrom(ControlMessage update)
            throws ProtocolException {
        if (update.type() != MessageType.ALERT_UPDATE) {
            throw new ProtocolException("Expected ALERT_UPDATE");
        }

        if (!incidentId.equals(update.field(1))) {
            throw new ProtocolException(
                    "Update incident ID does not match local state");
        }

        try {
            return new KnownIncident(
                    incidentId,
                    Long.parseLong(update.field(2)),
                    category,
                    location,
                    Severity.valueOf(update.field(3)),
                    IncidentStatus.ACTIVE,
                    update.field(4),
                    update.field(5),
                    attachment);
        } catch (IllegalArgumentException exception) {
            throw new ProtocolException(
                    "Invalid ALERT_UPDATE: " + exception.getMessage());
        }
    }

    //Applies a live ALL_CLEAR to an incident already known by the client.
    public KnownIncident closedFrom(ControlMessage allClear)
            throws ProtocolException {
        if (allClear.type() != MessageType.ALL_CLEAR) {
            throw new ProtocolException("Expected ALL_CLEAR");
        }

        if (!incidentId.equals(allClear.field(1))) {
            throw new ProtocolException(
                    "Closure incident ID does not match local state");
        }

        try {
            return closed(Long.parseLong(allClear.field(2)));
        } catch (IllegalArgumentException exception) {
            throw new ProtocolException(
                    "Invalid ALL_CLEAR: " + exception.getMessage());
        }
    }
}
