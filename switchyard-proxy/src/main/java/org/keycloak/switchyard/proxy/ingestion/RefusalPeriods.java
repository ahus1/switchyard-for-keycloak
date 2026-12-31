// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;

import org.keycloak.switchyard.common.ClusterName;

/**
 * Tells the periods in which a target's queue refuses batches, so a catch-up that refuses and accepts again every cycle logs one line at its start and one
 * at its end (R-DLV-10, D-400): a period starts at the first refusal after a quiet interval and ends once the queue has accepted batches for a whole interval
 * without a refusal; the changes within it are logged at {@code DEBUG}.
 */
final class RefusalPeriods {

    /** Where the lines go. */
    interface Lines {
        void info(String line);

        void debug(String line);
    }

    private static final class Period {
        final Instant start;
        long refused;
        boolean refusing = true;
        Instant acceptingSince;

        Period(Instant start) {
            this.start = start;
        }
    }

    private final Clock clock;
    private final Duration interval;
    private final Lines lines;
    private final Map<ClusterName, Period> periods = new EnumMap<>(ClusterName.class);

    RefusalPeriods(Clock clock, Duration interval, Lines lines) {
        this.clock = clock;
        this.interval = interval;
        this.lines = lines;
    }

    synchronized void refused(ClusterName target, String reason) {
        Period period = periods.get(target);
        if (period == null) {
            periods.put(target, period = new Period(clock.instant()));
            period.refused = 1;
            lines.info(Character.toUpperCase(reason.charAt(0)) + reason.substring(1) + ", and the controller refuses batches; the sources' outboxes keep them and send them again");
            return;
        }
        period.refused++;
        if (!period.refusing) {
            period.refusing = true;
            period.acceptingSince = null;
            lines.debug("The queue for " + target + " refuses batches again");
        }
    }

    /** The queue accepts batches now; {@code accepting} is whether it does, as the store says. */
    synchronized void accepting(ClusterName target, boolean accepting) {
        Period period = periods.get(target);
        if (period == null || !accepting || !period.refusing) {
            return;
        }
        period.refusing = false;
        period.acceptingSince = clock.instant();
        lines.debug("The queue for " + target + " accepts batches again");
    }

    /** Ends the periods whose queue accepted batches for a whole interval since its last refusal. */
    synchronized void tick() {
        Instant now = clock.instant();
        periods.entrySet().removeIf(entry -> {
            Period period = entry.getValue();
            if (period.refusing || Duration.between(period.acceptingSince, now).compareTo(interval) < 0) {
                return false;
            }
            lines.info("The queue for " + entry.getKey() + " accepts batches again; it refused " + period.refused + " batches over "
                    + Duration.between(period.start, period.acceptingSince).toSeconds() + " seconds");
            return true;
        });
    }
}
