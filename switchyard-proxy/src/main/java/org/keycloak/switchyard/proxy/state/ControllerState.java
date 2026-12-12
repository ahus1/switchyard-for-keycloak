// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.keycloak.switchyard.common.CaptureState;

/**
 * What the controller persists for the public proxies beside the mode, capture state, route and timeline: the desired-state version, the pending capture
 * operation, the return barrier, the controller-issued high-water marks and the proxy membership (feature 027, D-312).
 * It is {@link #EMPTY} until the membership logic uses it; the state file holds it in every write, also while it is empty.
 * Samples, applied versions and polling sessions are not persisted, so a restarted controller needs fresh reports before a barrier completes.
 *
 * @param desiredVersion       the version of the desired state that proxies apply, {@code 0} before the first one
 * @param pendingCapture       the capture start waiting for the freeze barrier, or {@code null}
 * @param returnBarrier        the version that every known proxy must acknowledge before recording may stop, or {@code null}
 * @param counterHighWater     the highest registration counter issued so far
 * @param sessionHighWater     the highest polling-session counter reserved so far; a new session starts above it
 * @param members              the members by instance ID, in order of first registration
 * @param releaseVersion       the desired-state version that last released the write freeze, {@code 0} if none did; a known proxy that has not applied it may still
 *                             enforce the freeze (R-STA-36), so it is kept across a restart
 */
public record ControllerState(long desiredVersion, PendingCapture pendingCapture, ReturnBarrier returnBarrier, long counterHighWater,
        long sessionHighWater, Map<String, Member> members, long releaseVersion) {

    public static final ControllerState EMPTY = new ControllerState(0, null, null, 0, 0, Map.of(), 0);

    public ControllerState(long desiredVersion, PendingCapture pendingCapture, ReturnBarrier returnBarrier, long counterHighWater, long sessionHighWater,
            Map<String, Member> members) {
        this(desiredVersion, pendingCapture, returnBarrier, counterHighWater, sessionHighWater, members, 0);
    }

    /** The same state at {@code version} with {@code barrier} as its return barrier, or none; everything else, the release version included, is kept. */
    public ControllerState published(long version, ReturnBarrier barrier) {
        return new ControllerState(version, pendingCapture, barrier, counterHighWater, sessionHighWater, members, releaseVersion);
    }

    /** The number of prior incarnations that a member keeps. */
    public static final int MAX_PRIOR_INCARNATIONS = 16;

    public ControllerState {
        members = members == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(members));
    }

    /** A capture start that waits for the freeze barrier of {@code version} and that an operator may cancel. */
    public record PendingCapture(CaptureState target, long version, Instant requestedAt, String by) {

        public PendingCapture {
            Objects.requireNonNull(target);
            Objects.requireNonNull(requestedAt);
        }
    }

    /** The desired-state version of a return that all known proxies must acknowledge. */
    public record ReturnBarrier(long version, Instant at, String by) {

        public ReturnBarrier {
            Objects.requireNonNull(at);
        }
    }

    /** Whether a member counts in barriers: only an active one does. */
    public enum MemberState {
        ACTIVE, CLOSED, FENCED
    }

    /**
     * A proxy instance.
     *
     * @param registrationCounter the counter issued to the current incarnation, which advances when the registration closes
     * @param priorIncarnations   the earlier incarnations, oldest first, bounded to {@link #MAX_PRIOR_INCARNATIONS}
     */
    public record Member(String instanceId, String incarnationId, long registrationCounter, MemberState state, List<String> priorIncarnations) {

        public Member {
            Objects.requireNonNull(instanceId);
            Objects.requireNonNull(incarnationId);
            Objects.requireNonNull(state);
            List<String> prior = priorIncarnations == null ? List.of() : priorIncarnations;
            priorIncarnations = List.copyOf(prior.size() > MAX_PRIOR_INCARNATIONS ? prior.subList(prior.size() - MAX_PRIOR_INCARNATIONS, prior.size()) : prior);
        }
    }
}
