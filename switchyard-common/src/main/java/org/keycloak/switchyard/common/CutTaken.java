// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A source's answer when the controller takes a fixed cut of its outstanding obligations for a switch (R-PRX-156, D-359).
 *
 * @param cutId   the cut, absent when the source refused it because it does not record the epoch
 * @param members how many obligations the cut holds; the statement that took the cut counts them, no extra count runs
 * @param state   the capture state the source holds
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CutTaken(String cutId, Long members, CaptureRecord state) {

    /** Whether the source took the cut. */
    public boolean taken() {
        return cutId != null;
    }
}
