// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.keycloak.switchyard.common.ClusterName;

/** What blocks a step of the advice or refuses a cutover: a state or refusal code and the cluster it concerns, null when it concerns none. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record Blocker(StatusCode code, ClusterName cluster) {
}
