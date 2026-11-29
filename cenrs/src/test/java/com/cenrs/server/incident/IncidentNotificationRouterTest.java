package com.cenrs.server.incident;

import com.cenrs.contract.AlertCategory;
import com.cenrs.contract.CampusLocation;
import com.cenrs.contract.ClientProfile;
import com.cenrs.contract.ClientRole;
import com.cenrs.contract.Incident;
import com.cenrs.contract.IncidentStatus;
import com.cenrs.contract.Severity;
import com.cenrs.contract.Subscription;
import com.cenrs.contract.fake.FakePorts;
import com.cenrs.contract.port.IncidentEventSinkPort;
import com.cenrs.protocol.ControlMessage;
import com.cenrs.protocol.MessageType;
import com.cenrs.protocol.UdpMessageCodec;
import com.cenrs.server.delivery.AcknowledgementScheduler;
import com.cenrs.server.delivery.InMemoryDeliveryStateRepository;
import com.cenrs.server.subscription.SubscriptionService;
import org.junit.Before;
import org.junit.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class IncidentNotificationRouterTest {
    private final UdpMessageCodec codec = new UdpMessageCodec();

    private FakePorts.Registry registry;
    private FakePorts.Subscriptions subscriptionStore;
    private FakePorts.Incidents incidents;
    private FakePorts.Transport transport;
    private AcknowledgementScheduler acknowledgements;
    private List<Runnable> afterCommit;
    private IncidentNotificationRouter router;

    @Before
    public void setUp() {
        registry = new FakePorts.Registry();
        subscriptionStore = new FakePorts.Subscriptions();
        incidents = new FakePorts.Incidents();
        transport = new FakePorts.Transport();
        afterCommit = new ArrayList<>();

        SubscriptionService subscriptions = new SubscriptionService(
                registry,
                subscriptionStore,
                transport,
                codec
        );

        acknowledgements = new AcknowledgementScheduler(
                Clock.systemUTC(),
                new FakePorts.Scheduler(),
                new InMemoryDeliveryStateRepository(),
                transport
        );

        router = new IncidentNotificationRouter(
                subscriptions,
                registry,
                incidents,
                transport,
                codec,
                acknowledgements,
                afterCommit::add,
                new NoOpIncidentSink()
        );
    }

    @Test
    public void initialAlertContainsFullStateAndUniqueRequestPerRecipient()
            throws Exception {
        addSubscriber("Alice", 5001, true);
        addSubscriber("Bob", 5002, true);

        Incident incident = incident(
                1,
                Severity.WARNING,
                IncidentStatus.ACTIVE
        );
        incidents.create(incident);

        router.onCreated(incident);

        // Notifications must wait until the incident transaction commits.
        assertTrue(transport.sentMessages().isEmpty());
        commit();

        assertEquals(2, transport.sentMessages().size());

        Set<String> requestNumbers = new HashSet<>();

        for (var sent : transport.sentMessages()) {
            ControlMessage alert = codec.decode(sent.message());

            assertEquals(MessageType.ALERT, alert.type());
            assertEquals("INC100", alert.field(1));
            assertEquals("FIRE", alert.field(3));
            assertEquals("HALL", alert.field(4));
            assertEquals("WARNING", alert.field(5));

            requestNumbers.add(alert.field(0));
        }

        assertEquals(2, requestNumbers.size());
    }

    @Test
    public void warningUpdateTargetsCurrentMatchesAndRecordsThem()
            throws Exception {
        addSubscriber("Alice", 5001, true);
        addSubscriber("Bob", 5002, false);

        Incident update = incident(
                2,
                Severity.WARNING,
                IncidentStatus.ACTIVE
        );
        incidents.create(update);

        router.onUpdated(update);

        assertTrue(transport.sentMessages().isEmpty());
        commit();

        assertEquals(1, transport.sentMessages().size());

        ControlMessage message = codec.decode(
                transport.sentMessages().getFirst().message()
        );

        assertEquals(MessageType.ALERT_UPDATE, message.type());

        assertEquals(
                List.of(
                        message.field(0),
                        "INC100",
                        "2",
                        "WARNING",
                        "Updated title",
                        "Updated description"
                ),
                message.fields()
        );

        assertEquals(
                Set.of("Alice"),
                incidents.findRecipients("INC100")
        );

        assertEquals(0, acknowledgements.pendingCount());
    }

    @Test
    public void criticalUpdateUsesReliableDelivery() {
        addSubscriber("Alice", 5001, true);

        Incident update = incident(
                2,
                Severity.CRITICAL,
                IncidentStatus.ACTIVE
        );
        incidents.create(update);

        router.onUpdated(update);
        commit();

        assertEquals(1, transport.sentMessages().size());
        assertEquals(1, acknowledgements.pendingCount());
    }

    @Test
    public void allClearUsesHistoricalAndCurrentRecipientsWithoutDuplicates()
            throws Exception {
        addSubscriber("Alice", 5001, false);
        addSubscriber("Bob", 5002, true);

        Incident closed = incident(
                3,
                Severity.WARNING,
                IncidentStatus.CLOSED
        );
        incidents.create(closed);

        incidents.recordRecipients(
                "INC100",
                Set.of("Alice", "Bob")
        );

        router.onClosed(closed, "Building reopened");
        commit();

        assertEquals(2, transport.sentMessages().size());
        assertEquals(2, acknowledgements.pendingCount());

        Set<Integer> destinations = new HashSet<>();

        for (var sent : transport.sentMessages()) {
            ControlMessage message = codec.decode(sent.message());

            assertEquals(MessageType.ALL_CLEAR, message.type());
            assertEquals("INC100", message.field(1));
            assertEquals("3", message.field(2));
            assertEquals("Building reopened", message.field(3));

            destinations.add(sent.destination().getPort());
        }

        assertEquals(Set.of(5001, 5002), destinations);
    }

    private void addSubscriber(
            String name,
            int udpPort,
            boolean matching
    ) {
        registry.addIfAbsent(new ClientProfile(
                name,
                ClientRole.SUBSCRIBER,
                "127.0.0.1",
                udpPort,
                udpPort + 1000
        ));

        if (matching) {
            subscriptionStore.add(
                    name,
                    new Subscription(
                            CampusLocation.HALL,
                            AlertCategory.FIRE
                    )
            );
        }
    }

    private Incident incident(
            long version,
            Severity severity,
            IncidentStatus status
    ) {
        return new Incident(
                "INC100",
                version,
                AlertCategory.FIRE,
                CampusLocation.HALL,
                severity,
                status,
                "Updated title",
                "Updated description",
                "map.pdf",
                "Publisher"
        );
    }

    private void commit() {
        List.copyOf(afterCommit).forEach(Runnable::run);
        afterCommit.clear();
    }

    private static final class NoOpIncidentSink
            implements IncidentEventSinkPort {
        @Override
        public void onCreated(Incident incident) {
        }

        @Override
        public void onUpdated(Incident incident) {
        }

        @Override
        public void onClosed(Incident incident, String reason) {
        }
    }
}