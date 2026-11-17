// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A node's answer on its capture endpoint (R-WIRE-12, R-CAP-5).
 *
 * @param record                the record the node acts on, or its default capture state without a stored time
 * @param stored                whether the database has a capture record; {@code false} marks the default of R-CAP-4
 * @param ageMillis             how long ago the record was stored, by the node's clock; {@code null} without a record
 * @param refreshIntervalMillis how often the node reads the record again at the latest (R-CAP-2)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CaptureReport(ClusterName cluster, CaptureRecord record, boolean stored, Long ageMillis, long refreshIntervalMillis) {
}
