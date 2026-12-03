package com.cenrs.server.delivery;

import org.junit.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class DeliveryStatisticsTest {

    private DeliveryState record(
            long requestNumber,
            DeliveryState.Status status,
            int attempts) {

        return new DeliveryState(
                new DeliveryKey(
                        requestNumber,
                        "INC100",
                        1,
                        "Alice"
                ),
                status,
                attempts,
                Instant.EPOCH
        );
    }

    @Test
    public void countsFinalAndPendingDeliveriesSeparately() {
        var stats = DeliveryStatistics.from(List.of(
                record(1, DeliveryState.Status.CONFIRMED, 1),
                record(2, DeliveryState.Status.CONFIRMED, 2),
                record(3, DeliveryState.Status.UNCONFIRMED, 3),
                record(4, DeliveryState.Status.PENDING, 2)
        ));

        assertEquals(4, stats.total());
        assertEquals(2, stats.confirmed());
        assertEquals(1, stats.unconfirmed());
        assertEquals(1, stats.pending());
        assertEquals(8, stats.transmissions());
        assertEquals(4, stats.retransmissions());

        // Two of the three completed deliveries were confirmed.
        assertTrue(stats.format().contains("66.7%"));
    }

    @Test
    public void emptyHistoryHasNoPercentage() {
        var stats = DeliveryStatistics.from(List.of());

        assertEquals(0, stats.total());
        assertEquals(0, stats.retransmissions());
        assertTrue(stats.format().contains("N/A"));
    }

    @Test
    public void pendingHistoryHasNoCompletedPercentage() {
        var stats = DeliveryStatistics.from(List.of(
                record(1, DeliveryState.Status.PENDING, 3)
        ));

        assertEquals(2, stats.retransmissions());
        assertTrue(stats.format().contains("N/A"));
    }
}