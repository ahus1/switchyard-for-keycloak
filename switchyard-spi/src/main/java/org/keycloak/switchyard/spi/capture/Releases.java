// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.Release;

/**
 * The node's releases of retired obligations (R-SPI-125, D-391): each run claims the due rows of a realm, up to {@link Release#MAX_OBLIGATIONS},
 * sends them as one release by the route of the batches, and sends the next release at once while the last one was acknowledged and filled up,
 * so releases keep pace with retirements; a failure ends the run, and the claimed rows come due again after the backoff of R-SPI-80.
 */
public final class Releases {

    private static final Logger LOG = Logger.getLogger(Releases.class);

    /** The release rows of the node's database, each call in a transaction of its own. */
    public interface Store {

        List<String> dueRealms(String epoch, long now);

        /** Claims and commits; returns the realm's name and the claimed obligations, or null for a realm that no longer exists. */
        Claimed claim(String epoch, String realmId, long now, long holdUntil, int limit);

        void acknowledged(List<String> obligationIds);

        void failed(List<String> obligationIds, long dueAt);
    }

    /** The claimed obligations of a realm. */
    public record Claimed(String realm, List<String> obligationIds) {
    }

    /** Sends a release; returns null once acknowledged, or why not. */
    public interface Sender {

        String send(CaptureRoute route, Release release);
    }

    private final ClusterName source;
    private final Supplier<CaptureRecord> capture;
    private final Store store;
    private final Sender sender;
    private final LongSupplier clock;
    private final long holdMillis;
    private final Predicate<CaptureRoute> ready;
    private long failingSince = -1;

    /** {@code holdMillis} is how long a claim keeps other nodes from sending its rows, at least the send's timeout; {@code ready} says whether a release may go by the route now. */
    public Releases(ClusterName source, Supplier<CaptureRecord> capture, Store store, Sender sender, LongSupplier clock, long holdMillis,
            Predicate<CaptureRoute> ready) {
        this.source = source;
        this.capture = capture;
        this.store = store;
        this.sender = sender;
        this.clock = clock;
        this.holdMillis = holdMillis;
        this.ready = ready;
    }

    /** Sends what is due while the node records; returns the number of obligations whose release the other cluster acknowledged. */
    public synchronized int run() {
        CaptureRecord record = capture.get();
        if (record == null || record.state() != CaptureState.RECORDING || record.recordingEpoch() == null) {
            return 0;
        }
        String epoch = record.recordingEpoch();
        CaptureRoute route = record.route();
        if (!ready.test(route)) {
            // R-SPI-126, R-SPI-128: nothing is claimed while the other cluster is not ready
            return 0;
        }
        int released = 0;
        for (String realmId : store.dueRealms(epoch, clock.getAsLong())) {
            while (true) {
                long now = clock.getAsLong();
                Claimed claimed = store.claim(epoch, realmId, now, now + holdMillis, Release.MAX_OBLIGATIONS);
                if (claimed == null || claimed.obligationIds().isEmpty()) {
                    break;
                }
                String failure = sender.send(route, new Release(source, claimed.realm(), epoch, claimed.obligationIds()));
                if (failure != null) {
                    long failedAt = clock.getAsLong();
                    if (failingSince < 0) {
                        failingSince = failedAt;
                    }
                    store.failed(claimed.obligationIds(), failedAt + GroupDispatch.backoff(failedAt - failingSince));
                    LOG.debugf("A release of %d obligations of realm %s failed, it goes again later: %s", claimed.obligationIds().size(), realmId,
                            failure);
                    return released;
                }
                failingSince = -1;
                store.acknowledged(claimed.obligationIds());
                released += claimed.obligationIds().size();
                if (claimed.obligationIds().size() < Release.MAX_OBLIGATIONS) {
                    break;
                }
            }
        }
        return released;
    }
}
