// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * What the extension's preflight endpoint answers: the facts that a cluster's database holds (R-PRE-7, R-PRE-8, D-172).
 *
 * @param databaseVendor  the database's product name, as the JDBC driver reports it
 * @param databaseVersion the database's product version
 * @param realms          the realms with a fact to report, sorted by name
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DatabaseFacts(String databaseVendor, String databaseVersion, List<Realm> realms) {

    public DatabaseFacts {
        realms = realms == null ? List.of() : List.copyOf(realms);
    }

    /**
     * A realm's facts.
     *
     * @param name              the realm's name
     * @param userManagedAccess whether the realm allows user-managed access (R-PRE-6, L-26)
     * @param workflows         the enabled workflows that could run twice or not at all across a switch, sorted by name (R-PRE-5, L-28)
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Realm(String name, boolean userManagedAccess, List<Workflow> workflows) {

        public Realm {
            workflows = workflows == null ? List.of() : List.copyOf(workflows);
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
     * @param code   what the workflow does
     * @param detail the duration of a delayed step or of the schedule; {@code null} for scheduled steps
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Reason(WorkflowReason code, String detail) {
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
