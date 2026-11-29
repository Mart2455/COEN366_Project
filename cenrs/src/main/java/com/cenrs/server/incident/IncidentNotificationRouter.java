package com.cenrs.server.incident;

import com.cenrs.contract.ClientProfile;
import com.cenrs.contract.Incident;
import com.cenrs.contract.port.IncidentEventSinkPort;
import com.cenrs.contract.port.IncidentStorePort;
import com.cenrs.contract.port.RegistryPort;
import com.cenrs.contract.port.TransportPort;
import com.cenrs.protocol.ControlMessage;
import com.cenrs.protocol.MessageType;
import com.cenrs.protocol.ProtocolException;
import com.cenrs.protocol.UdpMessageCodec;
import com.cenrs.server.delivery.AcknowledgementScheduler;
import com.cenrs.server.delivery.DeliveryKey;
import com.cenrs.server.subscription.SubscriptionService;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.function.Consumer;

/** Sends the initial UDP ALERT notification for each newly created incident. */
public final class IncidentNotificationRouter
        implements IncidentEventSinkPort {

    private final SubscriptionService subscriptions;
    private final RegistryPort registry;
    private final IncidentStorePort incidents;
    private final TransportPort transport;
    private final UdpMessageCodec codec;
    private final AcknowledgementScheduler acknowledgements;
    private final Consumer<Runnable> afterCommit;
    private final IncidentEventSinkPort observer;
    private final AtomicLong requestNumbers = new AtomicLong(1);

    public IncidentNotificationRouter(
            SubscriptionService subscriptions,
            RegistryPort registry,
            IncidentStorePort incidents,
            TransportPort transport,
            UdpMessageCodec codec,
            AcknowledgementScheduler acknowledgements,
            Consumer<Runnable> afterCommit,
            IncidentEventSinkPort observer
    ) {
        this.subscriptions = Objects.requireNonNull(subscriptions);
        this.registry = Objects.requireNonNull(registry);
        this.incidents = Objects.requireNonNull(incidents);
        this.transport = Objects.requireNonNull(transport);
        this.codec = Objects.requireNonNull(codec);
        this.acknowledgements = Objects.requireNonNull(acknowledgements);
        this.afterCommit = Objects.requireNonNull(afterCommit);
        this.observer = Objects.requireNonNull(observer);
    }

    @Override
    public void onCreated(Incident incident) {
        Set<ClientProfile> recipients =
                subscriptions.findMatchingSubscribers(
                        incident.location(),
                        incident.category()
                );

        incidents.recordRecipients(
                incident.incidentId(),
                recipients.stream()
                        .map(ClientProfile::name)
                        .collect(Collectors.toUnmodifiableSet())
        );

        recipients.stream()
                .sorted(Comparator.comparing(ClientProfile::name))
                .forEach(recipient -> sendAlert(recipient, incident));

        observer.onCreated(incident);
    }

    private void sendAlert(
            ClientProfile recipient,
            Incident incident
    ) {
        String requestNumber = nextRequestNumber();
        ControlMessage alert = ControlMessage.of(
                MessageType.ALERT,
                requestNumber,
                incident.incidentId(),
                Long.toString(incident.version()),
                incident.category().name(),
                incident.location().name(),
                incident.severity().name(),
                incident.title(),
                incident.description(),
                incident.attachment()
        );

        try {
            byte[] payload = codec.encode(alert);
            InetSocketAddress destination = new InetSocketAddress(
                    recipient.ipAddress(),
                    recipient.udpPort()
            );

            if (incident.severity().requiresAcknowledgement()) {
                DeliveryKey key = new DeliveryKey(
                        Long.parseLong(requestNumber),
                        incident.incidentId(),
                        incident.version(),
                        recipient.name()
                );
                afterCommit.accept(() -> sendReliably(key, destination, payload, recipient));
            } else {
                afterCommit.accept(
                        () -> sendOnce(destination, payload, recipient)
                );
            }
        } catch (ProtocolException | IllegalArgumentException exception) {
            System.err.println(
                    "[ALERT DISTRIBUTION ERROR] "
                            + recipient.name()
                            + ": "
                            + exception.getMessage()
            );
        }
    }

    private void sendReliably(
            DeliveryKey key,
            InetSocketAddress destination,
            byte[] payload,
            ClientProfile recipient
    ) {
        try {
            acknowledgements.sendReliably(key, destination, payload);
        } catch (IOException | RuntimeException exception) {
            logSendFailure(recipient, exception);
        }
    }

    private void sendOnce(
            InetSocketAddress destination,
            byte[] payload,
            ClientProfile recipient
    ) {
        try {
            transport.send(destination, payload);
        } catch (IOException exception) {
            logSendFailure(recipient, exception);
        }
    }

    private void logSendFailure(
            ClientProfile recipient,
            Exception exception
    ) {
        System.err.println(
                "[ALERT DISTRIBUTION ERROR] "
                        + recipient.name()
                        + ": "
                        + exception.getMessage()
        );
    }

    private String nextRequestNumber() {
        return Long.toString(
                requestNumbers.getAndUpdate(Math::incrementExact)
        );
    }


@Override
public void onUpdated(Incident incident) {
    Set<ClientProfile> recipients = subscriptions.findMatchingSubscribers(
            incident.location(),
            incident.category()
    );

    // Updates become part of the history later used by ALL_CLEAR.
    incidents.recordRecipients(
            incident.incidentId(),
            recipients.stream()
                    .map(ClientProfile::name)
                    .collect(Collectors.toUnmodifiableSet())
    );

    recipients.stream()
            .sorted(Comparator.comparing(ClientProfile::name))
            .forEach(recipient -> sendUpdate(recipient, incident));

    observer.onUpdated(incident);
}

@Override
public void onClosed(Incident incident, String reason) {
    Map<String, ClientProfile> recipientsByName = new TreeMap<>();

    // Current matches receive the closure even if they joined later.
    subscriptions.findMatchingSubscribers(
                    incident.location(),
                    incident.category()
            )
            .forEach(recipient ->
                    recipientsByName.put(recipient.name(), recipient)
            );

    // Previous recipients receive the closure even after unsubscribing.
    incidents.findRecipients(incident.incidentId()).stream()
            .map(registry::findByName)
            .flatMap(java.util.Optional::stream)
            .filter(recipient -> registry.isActive(recipient.name()))
            .filter(recipient -> recipient.role().canSubscribe())
            .forEach(recipient -> recipientsByName.putIfAbsent(
                    recipient.name(),
                    recipient
            ));

    incidents.recordRecipients(
            incident.incidentId(),
            recipientsByName.keySet()
    );

    recipientsByName.values().forEach(
            recipient -> sendAllClear(recipient, incident, reason)
    );

    observer.onClosed(incident, reason);
}

private void sendUpdate(ClientProfile recipient, Incident incident) {
    String requestNumber = nextRequestNumber();

    ControlMessage update = ControlMessage.of(
            MessageType.ALERT_UPDATE,
            requestNumber,
            incident.incidentId(),
            Long.toString(incident.version()),
            incident.severity().name(),
            incident.title(),
            incident.description()
    );

    sendNotification(
            recipient,
            incident,
            requestNumber,
            update,
            incident.severity().requiresAcknowledgement()
    );
}

private void sendAllClear(
        ClientProfile recipient,
        Incident incident,
        String reason
) {
    String requestNumber = nextRequestNumber();

    ControlMessage allClear = ControlMessage.of(
            MessageType.ALL_CLEAR,
            requestNumber,
            incident.incidentId(),
            Long.toString(incident.version()),
            reason
    );

    // Every ALL_CLEAR uses reliable delivery.
    sendNotification(
            recipient,
            incident,
            requestNumber,
            allClear,
            true
    );
}

private void sendNotification(
        ClientProfile recipient,
        Incident incident,
        String requestNumber,
        ControlMessage message,
        boolean reliable
) {
    try {
        byte[] payload = codec.encode(message);

        InetSocketAddress destination = new InetSocketAddress(
                recipient.ipAddress(),
                recipient.udpPort()
        );

        if (reliable) {
            DeliveryKey key = new DeliveryKey(
                    Long.parseLong(requestNumber),
                    incident.incidentId(),
                    incident.version(),
                    recipient.name()
            );

            afterCommit.accept(
                    () -> sendReliably(key, destination, payload, recipient)
            );
        } else {
            afterCommit.accept(
                    () -> sendOnce(destination, payload, recipient)
            );
        }
    } catch (ProtocolException | IllegalArgumentException exception) {
        logSendFailure(recipient, exception);
    }
}
}
