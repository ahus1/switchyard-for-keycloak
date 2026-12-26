// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.singleuse;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.common.util.Time;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.switchyard.common.SingleUseKeys;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.spi.capture.WriterCapture;

/**
 * Turns the single-use and revoked-token writes that took effect into the writer capture's obligations (R-SPI-34, R-SPI-41, D-40, D-42).
 * A failure to record is logged, as the write already took effect and must not fail Keycloak's request (C-5).
 */
final class SingleUseWrites {

    private static final Logger LOG = Logger.getLogger(SingleUseWrites.class);

    /** Where the writes go: the writer capture, or a test's list. */
    @FunctionalInterface
    interface Sink {
        void singleUse(KeycloakSession session, String realmId, SwitchyardPayload payload);
    }

    private SingleUseWrites() {
    }

    private static Sink sink(WriterCapture writer) {
        return writer == null ? null : writer::singleUse;
    }

    /** A record written with {@code put}, which Keycloak stores at the commit. */
    static void put(KeycloakSession session, WriterCapture writer, String key, long lifespanSeconds, Map<String, String> notes) {
        put(session, sink(writer), key, lifespanSeconds, notes);
    }

    static void put(KeycloakSession session, Sink writer, String key, long lifespanSeconds, Map<String, String> notes) {
        if (revoked(key)) {
            revoke(session, writer, revokedId(key), lifespanSeconds);
        } else {
            record(session, writer, key, wireKey -> new SingleUsePut(wireKey, expiry(lifespanSeconds), copy(notes)));
        }
    }

    /** A record written with {@code putIfAbsent}, without notes. */
    static void putIfAbsent(KeycloakSession session, WriterCapture writer, String key, long lifespanSeconds) {
        putIfAbsent(session, sink(writer), key, lifespanSeconds);
    }

    static void putIfAbsent(KeycloakSession session, Sink writer, String key, long lifespanSeconds) {
        if (revoked(key)) {
            revoke(session, writer, revokedId(key), lifespanSeconds);
        } else {
            record(session, writer, key, wireKey -> new SingleUsePut(wireKey, expiry(lifespanSeconds), null));
        }
    }

    /** A record written with {@code replace}, which keeps its lifespan; Keycloak never replaces or removes a revocation, it expires. */
    static void replace(KeycloakSession session, WriterCapture writer, String key, Map<String, String> notes) {
        replace(session, sink(writer), key, notes);
    }

    static void replace(KeycloakSession session, Sink writer, String key, Map<String, String> notes) {
        if (!revoked(key)) {
            record(session, writer, key, wireKey -> new SingleUsePut(wireKey, null, copy(notes)));
        }
    }

    /** The removal of a record. */
    static void remove(KeycloakSession session, WriterCapture writer, String key) {
        remove(session, sink(writer), key);
    }

    static void remove(KeycloakSession session, Sink writer, String key) {
        if (!revoked(key)) {
            record(session, writer, key, SingleUseRemove::new);
        }
    }

    /** A token that {@code RevokedTokenProvider} newly revoked. */
    static void revoke(KeycloakSession session, WriterCapture writer, String id, long lifespanSeconds) {
        revoke(session, sink(writer), id, lifespanSeconds);
    }

    static void revoke(KeycloakSession session, Sink writer, String id, long lifespanSeconds) {
        record(session, writer, id + SingleUseKeys.REVOKED_SUFFIX, wireKey -> new TokenRevoke(id, expiry(lifespanSeconds)));
    }

    /**
     * Locks the stripe of a record's key before Keycloak writes it, for the keys that {@link #record} records; a revocation is neither an update
     * nor an end, so it takes no stripe (D-390).
     */
    static void lock(KeycloakSession session, WriterCapture writer, String key) {
        if (writer == null || key == null || key.startsWith("code:") || key.startsWith("refreshLock:") || revoked(key)
                || !session.getTransactionManager().isActive()) {
            return;
        }
        try {
            String realmId = realm(session);
            if (realmId != null) {
                writer.lockKey(session, ParKeys.toWire(key, realmId));
            }
        } catch (RuntimeException e) {
            LOG.error("Could not lock a single-use record's key; an apply of the same key may cross this write", e);
        }
    }

    private static void record(KeycloakSession session, Sink writer, String key, Function<String, SwitchyardPayload> write) {
        // A-30, D-32: authorization codes and refresh locks matter only on the cluster that wrote them; writes also happen outside transactions
        if (writer == null || key == null || key.startsWith("code:") || key.startsWith("refreshLock:") || !session.getTransactionManager().isActive()) {
            return;
        }
        try {
            String realmId = realm(session);
            if (realmId != null) {
                writer.singleUse(session, realmId, write.apply(ParKeys.toWire(key, realmId)));
            }
        } catch (RuntimeException e) {
            LOG.error("Could not record a single-use record; fix the cause and reconcile the affected short-lived record", e);
        }
    }

    // D-43: both stores are global, so the realm only selects the apply endpoint
    private static String realm(KeycloakSession session) {
        RealmModel realm = session.getContext().getRealm();
        if (realm == null) {
            realm = session.realms().getRealmByName(Config.getAdminRealm());
        }
        return realm == null ? null : realm.getId();
    }

    private static long expiry(long lifespanSeconds) {
        return Time.currentTimeMillis() + lifespanSeconds * 1000;
    }

    private static boolean revoked(String key) {
        return key != null && key.endsWith(SingleUseKeys.REVOKED_SUFFIX);
    }

    private static String revokedId(String key) {
        return key.substring(0, key.length() - SingleUseKeys.REVOKED_SUFFIX.length());
    }

    // PAR records can carry notes without a value, which Map.copyOf rejects
    private static Map<String, String> copy(Map<String, String> notes) {
        return notes == null || notes.isEmpty() ? null : Collections.unmodifiableMap(new LinkedHashMap<>(notes));
    }
}
