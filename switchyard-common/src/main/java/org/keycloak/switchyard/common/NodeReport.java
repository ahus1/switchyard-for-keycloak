// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * What a node sends to the proxy's management interface about itself (R-CAP-12, R-PRE-7, D-171).
 *
 * @param cluster                the cluster the node belongs to
 * @param nodeName               the node's name, unique in its cluster
 * @param captureState           the node's capture state (R-CAP-12)
 * @param refreshIntervalMillis  how often the node sends its report and reads the capture record again; the proxy counts the node as not reporting after two of them (R-CAP-15)
 * @param cacheCluster           the name of the node's cache cluster; {@code null} without a transport
 * @param view                   the node's view of its cache cluster
 * @param sharedDatabase         the cache clusters that share the node's database, with their members
 * @param facts                  the facts the preflight compares (R-PRE-7)
 * @param sentAt                 the node's clock at sending, in epoch milliseconds
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record NodeReport(ClusterName cluster, String nodeName, CaptureState captureState, long refreshIntervalMillis, String cacheCluster,
        View view, List<CacheCluster> sharedDatabase, Facts facts, long sentAt) {

    public NodeReport {
        sharedDatabase = sharedDatabase == null ? List.of() : List.copyOf(sharedDatabase);
    }

    public NodeReport withSentAt(long sentAt) {
        return new NodeReport(cluster, nodeName, captureState, refreshIntervalMillis, cacheCluster, view, sharedDatabase, facts, sentAt);
    }

    /**
     * A cache cluster's view.
     *
     * @param id      the view's ID; {@code null} without a transport
     * @param members the names of the members in the view
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record View(String id, List<String> members) {

        public View {
            members = members == null ? List.of() : List.copyOf(members);
        }
    }

    /**
     * A cache cluster that shares the node's database.
     *
     * @param name    the cache cluster's name
     * @param members the names of its members
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CacheCluster(String name, List<String> members) {

        public CacheCluster {
            members = members == null ? List.of() : List.copyOf(members);
        }
    }

    /**
     * The per-node facts of R-PRE-7, apart from the node's clock, which is {@code sentAt}.
     *
     * @param switchyardVersion     the version of the extension
     * @param keycloakVersion       the Keycloak version
     * @param keyId                 the ID of the encryption key, never the key
     * @param dispatchTimeoutMillis the dispatch timeout
     * @param providers             the loaded provider IDs of each SPI the extension wraps and of the realm and admin realm resource SPIs, by SPI ID
     * @param bypassedWrappers      the wrappers that an option bypasses (R-PRE-6)
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Facts(String switchyardVersion, String keycloakVersion, String keyId, long dispatchTimeoutMillis,
            Map<String, List<String>> providers, List<String> bypassedWrappers) {

        public Facts {
            providers = providers == null ? Map.of() : Map.copyOf(providers);
            bypassedWrappers = bypassedWrappers == null ? List.of() : List.copyOf(bypassedWrappers);
        }
    }
}
