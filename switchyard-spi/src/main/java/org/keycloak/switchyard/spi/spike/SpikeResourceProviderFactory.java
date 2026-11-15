// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.spike;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;

import org.keycloak.Config;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.provider.Provider;
import org.keycloak.provider.ProviderFactory;
import org.keycloak.services.resource.RealmResourceProvider;
import org.keycloak.services.resource.RealmResourceProviderFactory;
import org.keycloak.switchyard.spi.Switchyard;
import org.keycloak.switchyard.spi.Wrapping;

/**
 * T-39 spike code, removed by T-46: {@code /realms/{realm}/switchyard-spike}, enabled only with the system property
 * {@code switchyard.spike.probe}; otherwise it answers {@code 404}.
 * <ul>
 * <li>{@code GET providers}: the default factory and the provider of each wrapped SPI (D-39);</li>
 * <li>{@code POST lock}: one NOWAIT lock attempt through JPQL on users and user sessions, held for a while (D-38).</li>
 * </ul>
 */
public final class SpikeResourceProviderFactory implements RealmResourceProviderFactory {

    private static final List<String> SPIS = List.of("org.keycloak.models.SingleUseObjectProvider", "org.keycloak.models.RevokedTokenProvider",
            "org.keycloak.cluster.ClusterProvider");

    @Override
    public RealmResourceProvider create(KeycloakSession session) {
        return SpikeProbe.ENABLED ? new Resource(session) : null;
    }

    @Override
    public void init(Config.Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
    }

    @Override
    public void close() {
    }

    @Override
    public String getId() {
        return "switchyard-spike";
    }

    public static final class Resource implements RealmResourceProvider {

        private final KeycloakSession session;

        Resource(KeycloakSession session) {
            this.session = session;
        }

        @Override
        public Object getResource() {
            return this;
        }

        @Override
        public void close() {
        }

        @GET
        @Path("providers")
        @Produces(MediaType.APPLICATION_JSON)
        @SuppressWarnings("unchecked")
        public Map<String, Object> providers() {
            Map<String, Object> result = new LinkedHashMap<>();
            for (String name : SPIS) {
                Class<? extends Provider> spi;
                try {
                    spi = (Class<? extends Provider>) Class.forName(name, false, KeycloakSession.class.getClassLoader());
                } catch (ClassNotFoundException e) {
                    result.put(name, "absent");
                    continue;
                }
                KeycloakSessionFactory factory = session.getKeycloakSessionFactory();
                ProviderFactory<?> selected = factory.getProviderFactory(spi);
                Provider provider = session.getProvider(spi);
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("factories", factory.getProviderFactoriesStream(spi).map(f -> f.getId() + ":" + f.order()).sorted().toList());
                info.put("default", selected == null ? null : selected.getId());
                info.put("provider", provider == null ? null : provider.getClass().getName());
                if (selected != null && Switchyard.PROVIDER_ID.equals(selected.getId())) {
                    info.put("delegate", Wrapping.delegate(factory, spi, selected).map(ProviderFactory::getId).orElse(null));
                }
                result.put(name, info);
            }
            result.put("singleUseObjects()", session.singleUseObjects().getClass().getName());
            return result;
        }

        @POST
        @Path("lock")
        @Produces(MediaType.APPLICATION_JSON)
        public Map<String, Object> lock(@QueryParam("users") String users, @QueryParam("sessions") String sessions,
                @QueryParam("holdMillis") long holdMillis) {
            Map<String, Object> result = new LinkedHashMap<>();
            long start = System.nanoTime();
            KeycloakModelUtils.runJobInTransaction(session.getKeycloakSessionFactory(), locking -> {
                EntityManager em = locking.getProvider(JpaConnectionProvider.class).getEntityManager();
                try {
                    int lockedUsers = 0;
                    int lockedSessions = 0;
                    if (users != null) {
                        lockedUsers = em.createQuery("SELECT u FROM UserEntity u WHERE u.id IN :ids ORDER BY u.id")
                                .setParameter("ids", Arrays.asList(users.split(",")))
                                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                                .setHint("jakarta.persistence.lock.timeout", 0)
                                .getResultList().size();
                    }
                    if (sessions != null) {
                        lockedSessions = em.createQuery("SELECT s FROM PersistentUserSessionEntity s WHERE s.userSessionId IN :ids"
                                        + " ORDER BY s.userSessionId, s.offline")
                                .setParameter("ids", Arrays.asList(sessions.split(",")))
                                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                                .setHint("jakarta.persistence.lock.timeout", 0)
                                .getResultList().size();
                    }
                    result.put("outcome", "locked");
                    result.put("users", lockedUsers);
                    result.put("sessions", lockedSessions);
                    result.put("lockMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                    if (holdMillis > 0) {
                        Thread.sleep(holdMillis);
                    }
                } catch (PersistenceException e) {
                    result.put("outcome", "failed");
                    result.put("lockMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                    result.put("exception", e.getClass().getName());
                    Throwable root = e;
                    while (root.getCause() != null) {
                        root = root.getCause();
                    }
                    result.put("cause", root.getClass().getName() + ": " + root.getMessage());
                    locking.getTransactionManager().setRollbackOnly();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            });
            return result;
        }
    }
}
