// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * What the extension's preflight endpoint answers: the facts that a cluster's database holds (R-PRE-7, R-PRE-8, D-172).
 *
 * @param databaseVendor  the database's product name, as the JDBC driver reports it
 * @param databaseVersion the database's product version
 * @param realms          the realms with a fact to report, sorted by name
 * @param outbox          the exact counts of the cluster's outbox entries of the recording epoch; {@code null} without one (R-PRE-21)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DatabaseFacts(String databaseVendor, String databaseVersion, List<Realm> realms, OutboxSummary outbox) {

    public DatabaseFacts {
        realms = realms == null ? List.of() : List.copyOf(realms);
    }

    /**
     * A realm's facts.
     *
     * @param name              the realm's name
     * @param userManagedAccess whether the realm allows user-managed access (R-PRE-6, L-26)
     * @param workflows         the enabled workflows that could run twice or not at all across a switch, sorted by name (R-PRE-5, L-28)
     * @param ssfPollClients    the client IDs of the enabled SSF receivers whose stream delivers by poll, sorted (R-PRE-14, L-36)
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Realm(String name, boolean userManagedAccess, List<Workflow> workflows, List<String> ssfPollClients) {

        public Realm {
            workflows = workflows == null ? List.of() : List.copyOf(workflows);
            ssfPollClients = ssfPollClients == null ? List.of() : List.copyOf(ssfPollClients);
        }

        public Realm(String name, boolean userManagedAccess, List<Workflow> workflows) {
            this(name, userManagedAccess, workflows, List.of());
        }
    }

    /**
     * A workflow with the reasons why it could run twice or not at all across a switch.
     *
     * @param id      the workflow's ID
     * @param name    the workflow's name
     * @param reasons the reasons, at least one
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Workflow(String id, String name, List<Reason> reasons) {

        public Workflow {
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }
    }

    /**
     * A reason why a workflow could run twice or not at all.
     *
     * @param code     what the workflow does
     * @param detail   the duration of a delayed step or of the schedule; {@code null} for scheduled steps
     * @param position the delayed step's position in the workflow, from 1; {@code null} for the other reasons (R-PRE-10)
     * @param stepType the delayed step's provider ID, such as {@code notify-user} or {@code disable-user}; {@code null} for the other reasons
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Reason(WorkflowReason code, String detail, Integer position, String stepType) {

        public Reason(WorkflowReason code, String detail) {
            this(code, detail, null, null);
        }
    }

    /** Why a workflow could run twice or not at all across a switch (R-PRE-5). */
    public enum WorkflowReason {
        /** A step runs after a positive duration, from a scheduled task on either cluster. */
        DELAYED_STEP,
        /** The workflow's {@code schedule.after} activates it periodically on each cluster. */
        SCHEDULE,
        /** Steps wait in {@code WORKFLOW_STATE}, including failed ones, which the scheduled task runs again on either cluster. */
        SCHEDULED_STEPS
    }
}
