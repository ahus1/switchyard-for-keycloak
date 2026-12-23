// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import jakarta.persistence.EntityManager;
import org.keycloak.common.util.DurationConverter;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.workflow.Workflow;
import org.keycloak.models.workflow.WorkflowProvider;
import org.keycloak.models.workflow.WorkflowStateProvider;
import org.keycloak.models.workflow.WorkflowStep;
import org.keycloak.provider.ProviderFactory;
import org.keycloak.switchyard.common.DatabaseFacts;
import org.keycloak.switchyard.common.DatabaseFacts.Reason;
import org.keycloak.switchyard.common.DatabaseFacts.WorkflowReason;
import org.keycloak.switchyard.common.OutboxSummary;

/**
 * Reads the facts of the preflight endpoint from the cluster's database, without writing (R-PRE-5, R-PRE-6, R-PRE-8, R-PRE-10, R-PRE-14).
 * The workflow SPI is Keycloak's private SPI (A-64).
 */
final class DatabaseFactsReader {

    private static final String SCHEDULE_AFTER = "schedule.after";
    private static final String SSF_TRANSMITTER_ENABLED = "ssf.transmitterEnabled";
    private static final String SSF_ENABLED = "ssf.enabled";
    private static final String SSF_DELIVERY_METHOD = "ssf.stream.delivery.method";
    private static final Set<String> SSF_POLL_METHODS = Set.of("urn:ietf:rfc:8936", "https://schemas.openid.net/secevent/risc/delivery-method/poll");

    private DatabaseFactsReader() {
    }

    static DatabaseFacts read(KeycloakSession session, OutboxSummary outbox) {
        EntityManager em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
        String[] database = em.<Connection, String[]>callWithConnection(connection -> {
            DatabaseMetaData meta = connection.getMetaData();
            return new String[] {meta.getDatabaseProductName(), meta.getDatabaseProductVersion()};
        });
        @SuppressWarnings("unchecked")
        ProviderFactory<WorkflowProvider> workflows = (ProviderFactory<WorkflowProvider>) session.getKeycloakSessionFactory()
                .getProviderFactory(WorkflowProvider.class);
        RealmModel current = session.getContext().getRealm();
        List<DatabaseFacts.Realm> realms = new ArrayList<>();
        try {
            for (RealmModel realm : session.realms().getRealmsStream().sorted(Comparator.comparing(RealmModel::getName)).toList()) {
                List<DatabaseFacts.Workflow> risky = workflows == null ? List.of() : workflows(session, realm, workflows);
                List<String> pollClients = ssfPollClients(em, realm);
                if (realm.isUserManagedAccessAllowed() || !risky.isEmpty() || !pollClients.isEmpty()) {
                    realms.add(new DatabaseFacts.Realm(realm.getName(), realm.isUserManagedAccessAllowed(), risky, pollClients));
                }
            }
        } finally {
            session.getContext().setRealm(current);
        }
        return new DatabaseFacts(database[0], database[1], realms, outbox);
    }

    // the provider and each workflow bind to the context's realm when they are created
    private static List<DatabaseFacts.Workflow> workflows(KeycloakSession session, RealmModel realm, ProviderFactory<WorkflowProvider> factory) {
        session.getContext().setRealm(realm);
        WorkflowProvider provider = factory.create(session);
        try {
            WorkflowStateProvider state = session.getProvider(WorkflowStateProvider.class);
            List<DatabaseFacts.Workflow> result = new ArrayList<>();
            for (Workflow workflow : provider.getWorkflows().filter(Workflow::isEnabled).toList()) {
                List<Reason> reasons = new ArrayList<>();
                // getSteps() orders the steps by priority, as the workflow runs them
                List<WorkflowStep> steps = workflow.getSteps().toList();
                for (int i = 0; i < steps.size(); i++) {
                    WorkflowStep step = steps.get(i);
                    if (positive(step.getAfter())) {
                        reasons.add(new Reason(WorkflowReason.DELAYED_STEP, step.getAfter(), i + 1, step.getProviderId()));
                    }
                }
                String schedule = workflow.getConfig().getFirst(SCHEDULE_AFTER);
                if (schedule != null && !schedule.isBlank()) {
                    reasons.add(new Reason(WorkflowReason.SCHEDULE, schedule));
                }
                if (state != null && state.hasScheduledSteps(workflow.getId())) {
                    reasons.add(new Reason(WorkflowReason.SCHEDULED_STEPS, null));
                }
                if (!reasons.isEmpty()) {
                    result.add(new DatabaseFacts.Workflow(workflow.getId(), workflow.getName(), reasons));
                }
            }
            result.sort(Comparator.comparing(DatabaseFacts.Workflow::name, Comparator.nullsFirst(Comparator.naturalOrder())));
            return result;
        } finally {
            provider.close();
        }
    }

    /**
     * The enabled SSF receivers of a realm whose transmitter is on and whose stream delivers by poll (R-PRE-14).
     * The attributes are read by name, since 26.6 has no SSF, and filtered here, since Keycloak searches only attributes it declares searchable
     * and a value column compares unlike strings on some databases.
     */
    private static List<String> ssfPollClients(EntityManager em, RealmModel realm) {
        if (!Boolean.parseBoolean(realm.getAttribute(SSF_TRANSMITTER_ENABLED))) {
            return List.of();
        }
        List<Object[]> rows = em.createQuery("select a.client.clientId, a.name, a.value from ClientAttributeEntity a"
                + " where a.client.realmId = :realm and a.client.enabled = true and a.name in :names", Object[].class)
                .setParameter("realm", realm.getId()).setParameter("names", List.of(SSF_ENABLED, SSF_DELIVERY_METHOD)).getResultList();
        Map<String, Set<String>> matched = new TreeMap<>();
        for (Object[] row : rows) {
            String name = (String) row[1];
            String value = (String) row[2];
            if (SSF_ENABLED.equals(name) ? "true".equals(value) : SSF_POLL_METHODS.contains(value)) {
                matched.computeIfAbsent((String) row[0], k -> new HashSet<>()).add(name);
            }
        }
        return matched.entrySet().stream().filter(e -> e.getValue().size() == 2).map(Map.Entry::getKey).toList();
    }

    private static boolean positive(String duration) {
        try {
            return DurationConverter.isPositiveDuration(duration);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
