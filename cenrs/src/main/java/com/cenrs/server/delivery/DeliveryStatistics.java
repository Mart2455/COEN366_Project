package com.cenrs.server.delivery;

import java.util.List;
import java.util.Locale;

// A summary of reliable notification records, including restored records
public record DeliveryStatistics(
        long total,
        long confirmed,
        long unconfirmed,
        long pending,
        long transmissions,
        long retransmissions) {

    public static DeliveryStatistics from(List<DeliveryState> records) {
        long confirmed = 0;
        long unconfirmed = 0;
        long pending = 0;
        long transmissions = 0;

        for (DeliveryState record : records) {
            switch (record.status()) {
                case CONFIRMED -> confirmed++;
                case UNCONFIRMED -> unconfirmed++;
                case PENDING -> pending++;
            }

            transmissions += record.attempts();
        }

        // Each delivery's first transmission is not a retransmission.
        return new DeliveryStatistics(
                records.size(),
                confirmed,
                unconfirmed,
                pending,
                transmissions,
                transmissions - records.size()
        );
    }

    public String format() {
        long completed = confirmed + unconfirmed;

        // Pending deliveries have no final outcome yet.
        String rate = completed == 0
                ? "N/A"
                : String.format(
                        Locale.ROOT,
                        "%.1f%%",
                        100.0 * confirmed / completed
                );

        return String.format(
                Locale.ROOT,
                """
                [DELIVERY STATISTICS]
                  Scope           : reliable notifications; includes restored records
                  Deliveries      : %d
                  Confirmed       : %d
                  Unconfirmed     : %d
                  Pending         : %d
                  Transmissions   : %d
                  Retransmissions : %d
                  Confirmation    : %s of completed deliveries
                """,
                total,
                confirmed,
                unconfirmed,
                pending,
                transmissions,
                retransmissions,
                rate
        );
    }
}