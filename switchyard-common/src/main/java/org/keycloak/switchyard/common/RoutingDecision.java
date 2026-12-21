// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A routing and capture decision that the controller commits at a destination (R-PRX-157, R-PRX-158).
 *
 * @param generation the generation of the decision
 * @param destination the destination of the captured changes
 * @param captureState whether the cluster captures
 * @param route how the cluster sends its changes
 * @param recordingEpoch the UUID of the recording cycle the decision starts or continues; absent while sleeping
 * @param drainPhase the phase of a drain in progress; absent when none runs
 * @param drainFrom the cluster being drained; absent when no drain runs
 * @param drainDeadline epoch milliseconds by which the drain must end; absent when no drain runs
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RoutingDecision(long generation, ClusterName destination, CaptureState captureState, CaptureRoute route, String recordingEpoch,
        String drainPhase, ClusterName drainFrom, Long drainDeadline) {
}
