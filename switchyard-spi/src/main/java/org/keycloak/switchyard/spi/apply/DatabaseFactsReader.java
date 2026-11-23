// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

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

/**
 * Reads the facts of the preflight endpoint from the cluster's database, without writing (R-PRE-5, R-PRE-6, R-PRE-8).
 * The workflow SPI is Keycloak's private SPI (A-64).
 */
final class DatabaseFactsReader {

    private static final String SCHEDULE_AFTER = "schedule.after";

    private DatabaseFactsReader() {
    }

    static DatabaseFacts read(KeycloakSession session) {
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
                if (realm.isUserManagedAccessAllowed() || !risky.isEmpty()) {
                    realms.add(new DatabaseFacts.Realm(realm.getName(), realm.isUserManagedAccessAllowed(), risky));
                }
            }
        } finally {
            session.getContext().setRealm(current);
        }
        return new DatabaseFacts(database[0], database[1], realms);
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
                workflow.getSteps().map(WorkflowStep::getAfter).filter(DatabaseFactsReader::positive)
                        .forEach(after -> reasons.add(new Reason(WorkflowReason.DELAYED_STEP, after)));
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

    private static boolean positive(String duration) {
        try {
            return DurationConverter.isPositiveDuration(duration);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
