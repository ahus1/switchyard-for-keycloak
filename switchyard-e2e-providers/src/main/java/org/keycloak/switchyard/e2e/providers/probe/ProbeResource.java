// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers.probe;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.persistence.EntityManager;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.events.EventBuilder;
import org.keycloak.events.EventType;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.models.session.UserSessionPersisterProvider;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.storage.UserStorageUtil;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.transaction.JtaTransactionManagerLookup;

/**
 * Arms the probe's faults, runs writes that only an extension can make in one transaction, and reads markers through this node's own
 * database connection in a new transaction, as a competing observer would.
 */
public final class ProbeResource {

    private final KeycloakSession session;
    private final RealmModel realm;

    ProbeResource(KeycloakSession session, RealmModel realm) {
        this.session = session;
        this.realm = realm;
    }

    /** The body has {@code action} ({@code FAIL} or {@code PAUSE}) and optionally {@code entity}, {@code entityId}, {@code op}, {@code path} and {@code times}. */
    @POST
    @Path("arms")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, String> arm(Map<String, Object> body) {
        Object times = body.get("times");
        return Map.of("id", Probe.arm((String) body.get("action"), (String) body.get("entity"), (String) body.get("entityId"), (String) body.get("op"),
                (String) body.get("path"), times == null ? 1 : ((Number) times).intValue()));
    }

    @GET
    @Path("arms/{id}/reached")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Boolean> reached(@PathParam("id") String id, @QueryParam("timeoutMillis") long timeoutMillis) throws InterruptedException {
        return Map.of("reached", Probe.reached(id, timeoutMillis));
    }

    @POST
    @Path("arms/{id}/release")
    public void release(@PathParam("id") String id) {
        Probe.release(id);
    }

    @DELETE
    @Path("arms")
    public void disarm() {
        Probe.disarm();
    }

    /** Sets the recording epoch that later markers carry, in this request's transaction. */
    @POST
    @Path("epoch/{epoch}")
    public void epoch(@PathParam("epoch") long epoch) {
        em().createNativeQuery("UPDATE PROBE_STATE SET EPOCH = ?1 WHERE ID = 1").setParameter(1, epoch).executeUpdate();
    }

    /** Makes the writer capture record for the epoch in the body, on the route {@code route} (T-416). */
    @POST
    @Path("capture")
    @Consumes(MediaType.APPLICATION_JSON)
    public void record(Map<String, Object> body) {
        ProbeCapture.record((String) body.get("epoch"), CaptureRoute.valueOf((String) body.get("route")));
    }

    /** Makes sealing fail while {@code fail} is set, so a test sees that the writer then fails too. */
    @POST
    @Path("capture/sealing")
    @Consumes(MediaType.APPLICATION_JSON)
    public void sealing(Map<String, Object> body) {
        ProbeCapture.failSealing(Boolean.TRUE.equals(body.get("fail")));
    }

    /**
     * Starts the staged direct delivery (T-419) on the capture, sending to {@code peerUrl}; the body may have {@code slots}, {@code tickMillis}
     * and {@code sendMillis}.
     */
    @POST
    @Path("delivery")
    @Consumes(MediaType.APPLICATION_JSON)
    public void deliver(Map<String, Object> body) {
        ProbeDelivery.start(session.getKeycloakSessionFactory(), (String) body.get("peerUrl"), number(body, "slots", 4), number(body, "tickMillis", 1_000),
                number(body, "sendMillis", 30_000));
    }

    @GET
    @Path("delivery")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Integer> delivery() {
        return ProbeDelivery.counters();
    }

    /** Holds the probe's peer while {@code hold} is set, releasing what it held when cleared, and delays each request by {@code delayMillis}. */
    @POST
    @Path("peer")
    @Consumes(MediaType.APPLICATION_JSON)
    public void peer(Map<String, Object> body) {
        ProbePeer.configure(Boolean.TRUE.equals(body.get("hold")), number(body, "delayMillis", 0));
    }

    @POST
    @Path("peer/release/{user}")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Boolean> releasePeer(@PathParam("user") String user) {
        return Map.of("released", ProbePeer.release(user));
    }

    @GET
    @Path("peer")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> peerState() {
        return ProbePeer.state();
    }

    @DELETE
    @Path("delivery")
    public void stopDelivery() {
        ProbeDelivery.stop();
    }

    private static int number(Map<String, Object> body, String key, int fallback) {
        return body.get(key) == null ? fallback : ((Number) body.get(key)).intValue();
    }

    @DELETE
    @Path("capture")
    public void sleep() {
        ProbeCapture.sleep();
    }

    /**
     * Makes the requested writes for one user in this request's transaction, then rolls it back if {@code fail} is set. The body may have
     * {@code mirror}, {@code attribute}, {@code removeAttribute}, {@code federatedSet}, {@code federatedRemove}, {@code event} ({@code success} or {@code error}) with
     * {@code immediate} and {@code eventDetail}, {@code singleUse}, {@code userSession}, {@code removeRealmSessions}, {@code slowAttribute}, {@code sleepMillis} and {@code fail}.
     * {@code sleepMillis} holds the transaction open after its writes, before it completes; {@code slowAttribute} sets the attribute
     * {@code probe-slow}, which a test's deferred trigger can delay at commit (T-407).
     */
    @POST
    @Path("users/{id}/write")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, String> write(@PathParam("id") String id, Map<String, Object> body) {
        UserModel user = session.users().getUserById(realm, id);
        if (user == null) {
            throw new NotFoundException("no user " + id);
        }
        Map<String, String> result = new LinkedHashMap<>();
        if (Boolean.TRUE.equals(body.get("mirror"))) {
            session.setAttribute(Probe.MIRROR, Boolean.TRUE);
        }
        if (body.get("attribute") != null) {
            user.setSingleAttribute("probe", (String) body.get("attribute"));
        }
        if (Boolean.TRUE.equals(body.get("removeAttribute"))) {
            user.removeAttribute("probe");
        }
        if (body.get("federatedSet") != null) {
            UserStorageUtil.userFederatedStorage(session).setSingleAttribute(realm, id, "probe", (String) body.get("federatedSet"));
        }
        if (Boolean.TRUE.equals(body.get("federatedRemove"))) {
            UserStorageUtil.userFederatedStorage(session).removeAttribute(realm, id, "probe");
        }
        if (body.get("event") != null) {
            EventBuilder event = new EventBuilder(realm, session).event(EventType.UPDATE_PROFILE).user(user);
            // without it, Keycloak's default applies: errors immediately, successes inline
            if (body.get("immediate") != null) {
                event.storeImmediately(Boolean.TRUE.equals(body.get("immediate")));
            }
            if (body.get("eventDetail") != null) {
                event.detail("probe", (String) body.get("eventDetail"));
            }
            if ("error".equals(body.get("event"))) {
                event.error("probe");
            } else {
                event.success();
            }
        }
        if (body.get("singleUse") != null) {
            String key = (String) body.get("singleUse");
            result.put("singleUse", Boolean.toString(session.singleUseObjects().putIfAbsent(key, 300)));
            ProbeCapture.capture().singleUse(session, realm.getId(), new SingleUsePut(key, System.currentTimeMillis() + 300_000, null));
        }
        if (Boolean.TRUE.equals(body.get("userSession"))) {
            UserSessionModel userSession = session.sessions().createUserSession(KeycloakModelUtils.generateId(), realm, user, user.getUsername(),
                    "127.0.0.1", "probe", false, null, null, UserSessionModel.SessionPersistenceState.PERSISTENT);
            result.put("userSession", userSession.getId());
        }
        if (Boolean.TRUE.equals(body.get("removeRealmSessions"))) {
            session.getProvider(UserSessionPersisterProvider.class).removeUserSessions(realm, false);
        }
        if (body.get("slowAttribute") != null) {
            user.setSingleAttribute("probe-slow", (String) body.get("slowAttribute"));
        }
        if (body.get("sleepMillis") != null) {
            result.put("remainingMillis", String.valueOf(remainingMillis()));
            try {
                Thread.sleep(((Number) body.get("sleepMillis")).longValue());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        if (Boolean.TRUE.equals(body.get("fail"))) {
            throw new BadRequestException("probe rollback");
        }
        return result;
    }

    @GET
    @Path("single-use/{key}")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Boolean> singleUse(@PathParam("key") String key) {
        return Map.of("present", session.singleUseObjects().contains(key));
    }

    /** The committed markers of one owner or entity, read by this node in a transaction of its own. */
    @GET
    @Path("markers")
    @Produces(MediaType.APPLICATION_JSON)
    public List<Map<String, Object>> markers(@QueryParam("key") String key) {
        return KeycloakModelUtils.runJobInTransactionWithResult(session.getKeycloakSessionFactory(), observer -> {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = observer.getProvider(JpaConnectionProvider.class).getEntityManager()
                    .createNativeQuery("SELECT ENTITY, ENTITY_ID, OWNER, OP, PATH, NODE, SUPPRESSED, EPOCH, TX FROM PROBE_MARKER"
                            + " WHERE OWNER = ?1 OR ENTITY_ID LIKE ?2 ORDER BY ID")
                    .setParameter(1, key).setParameter(2, "%" + key + "%").getResultList();
            List<Map<String, Object>> markers = new ArrayList<>();
            for (Object[] row : rows) {
                Map<String, Object> marker = new LinkedHashMap<>();
                String[] names = {"entity", "entityId", "owner", "op", "path", "node", "suppressed", "epoch", "tx"};
                for (int i = 0; i < names.length; i++) {
                    marker.put(names[i], row[i]);
                }
                markers.add(marker);
            }
            return markers;
        });
    }

    /**
     * The transaction timeouts this node applies (T-407): Narayana's default, the one of this request's transaction and what is left of it,
     * and the configuration values from which Keycloak derives them and its overrides.
     */
    @GET
    @Path("timeouts")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> timeouts() {
        em().createNativeQuery("SELECT 1").getSingleResult();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("narayanaDefaultSeconds", invoke(null, "com.arjuna.ats.arjuna.coordinator.TxControl", "getDefaultTimeout"));
        result.put("remainingMillis", remainingMillis());
        Object config = invoke(null, "org.eclipse.microprofile.config.ConfigProvider", "getConfig");
        for (String name : List.of("quarkus.transaction-manager.default-transaction-timeout", "kc.transaction-default-timeout",
                "kc.transaction-setup-timeout", "kc.spi-connections-jpa--quarkus--migration-transaction-timeout", "kc.spi-dblock--jpa--lock-wait-timeout",
                "kc.spi-timer--basic--transaction-timeout")) {
            try {
                Object value = config.getClass().getMethod("getConfigValue", String.class).invoke(config, name);
                result.put(name, value.getClass().getMethod("getValue").invoke(value));
            } catch (ReflectiveOperationException | RuntimeException e) {
                result.put(name, "error: " + e);
            }
        }
        return result;
    }

    private Object transactionManager() {
        JtaTransactionManagerLookup lookup = session.getProvider(JtaTransactionManagerLookup.class);
        return lookup == null ? null : lookup.getTransactionManager();
    }

    /** What is left of this request's JTA transaction, from Narayana's {@code TransactionImple}, or -1 if unknown. */
    private long remainingMillis() {
        try {
            Object transaction = transactionManager().getClass().getMethod("getTransaction").invoke(transactionManager());
            return ((Number) transaction.getClass().getMethod("getRemainingTimeoutMills").invoke(transaction)).longValue();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return -1;
        }
    }

    private static Object invoke(Object target, String className, String method) {
        try {
            Class<?> type = target == null ? Class.forName(className, true, Thread.currentThread().getContextClassLoader()) : target.getClass();
            return type.getMethod(method).invoke(target);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "error: " + e;
        }
    }

    private EntityManager em() {
        return session.getProvider(JpaConnectionProvider.class).getEntityManager();
    }
}
