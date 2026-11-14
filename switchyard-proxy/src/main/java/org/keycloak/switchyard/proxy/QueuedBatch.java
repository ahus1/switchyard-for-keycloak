// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import org.keycloak.switchyard.common.SwitchyardBatch;

/** A batch the caller holds the claim on, with its assigned {@code seqId}. */
public record QueuedBatch(long seqId, SwitchyardBatch batch) {
}
