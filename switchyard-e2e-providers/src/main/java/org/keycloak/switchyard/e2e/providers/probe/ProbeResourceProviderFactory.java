// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers.probe;

import java.util.Set;

import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.keycloak.Config;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.provider.EnvironmentDependentProviderFactory;
import org.keycloak.provider.Provider;
import org.keycloak.services.resources.admin.AdminEventBuilder;
import org.keycloak.services.resources.admin.ext.AdminRealmResourceProvider;
import org.keycloak.services.resources.admin.ext.AdminRealmResourceProviderFactory;
import org.keycloak.services.resources.admin.fgap.AdminPermissionEvaluator;

/**
 * Registers {@code /admin/realms/{realm}/switchyard-probe} and, at startup, the probe's tables and Hibernate listeners (T-405).
 */
public final class ProbeResourceProviderFactory implements AdminRealmResourceProviderFactory, AdminRealmResourceProvider, EnvironmentDependentProviderFactory {
    @Override
    public boolean isSupported(Config.Scope config) {
        return Probe.ACTIVE;
    }

    @Override
    public AdminRealmResourceProvider create(KeycloakSession session) {
        return this;
    }

    @Override
    public Object getResource(KeycloakSession session, RealmModel realm, AdminPermissionEvaluator auth, AdminEventBuilder adminEvent) {
        auth.realm().requireManageRealm();
        return new ProbeResource(session, realm);
    }

    @Override
    public void init(Config.Scope scope) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        KeycloakModelUtils.runJobInTransaction(factory, session -> {
            EntityManager em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
            em.unwrap(Session.class).doWork(Probe::createSchema);
            ProbeRowListener.register(em.getEntityManagerFactory());
            ProbeCapture.register(em.getEntityManagerFactory());
        });
    }

    // Keycloak runs postInit in hash order otherwise, and the JPA factory sets its EntityManagerFactory only in its own postInit
    @Override
    public Set<Class<? extends Provider>> dependsOn() {
        return Set.of(JpaConnectionProvider.class);
    }

    @Override
    public void close() {
    }

    @Override
    public String getId() {
        return "switchyard-probe";
    }
}
