// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.time.Duration;

import org.keycloak.switchyard.proxy.state.ProxyMembership.Outcome;
import org.keycloak.switchyard.proxy.state.ProxyMembership.Result;

/**
 * The private, authenticated contract between a proxy and the controller (feature 027, plan "Desired state, rules and long polling").
 * Every call is a JSON {@code POST} under the controller's {@code /q/switchyard/} paths with the bearer secret.
 * A call answers {@code 200} with its result, or {@code 409} with {@code {"outcome":…,"value":…}} when {@link ProxyMembership} refuses it;
 * the poll answers the full {@link DesiredState} with {@code 200}, and anything else, such as {@code 401}, is a failure the proxy retries.
 */
public final class ControllerProtocol {

    public static final String COUNTER_PATH = "/q/switchyard/proxy/counter";
    public static final String REGISTER_PATH = "/q/switchyard/proxy/register";
    public static final String SESSION_PATH = "/q/switchyard/proxy/session";
    public static final String POLL_PATH = "/q/switchyard/proxy/poll";
    public static final String DEPART_PATH = "/q/switchyard/proxy/depart";
    /** The hold call: {@code {"target":…,"keys":[…]}} in UTF-8 of at most 1 MiB answers {@code 200} with {@code {"outcome":"NONE|RELEASED|TIMEOUT"}} once no queued batch names a key or the hold timeout passed (R-PRX-132);
     * {@code 400} and {@code 413} refuse a malformed or too large call, which is no outage. */
    public static final String HOLD_PATH = "/q/switchyard/proxy/hold";

    /** The longest the controller holds a poll without a new version (R-PRX-117). */
    public static final Duration LONG_POLL = Duration.ofSeconds(10);

    /** During draining and closing, refresh the proxy's counts more frequently. */
    public static final Duration DRAIN_LONG_POLL = Duration.ofSeconds(1);

    /** The longest rules document the controller distributes, in UTF-8 bytes (the limit of the rules file). */
    public static final int MAX_RULES_BYTES = 1024 * 1024;

    /**
     * The longest poll request body the controller route must accept, in bytes: 6 MiB of JSON string for a rules text of {@link #MAX_RULES_BYTES}, whose every byte may be escaped
     * as a six-character unicode escape, {@link ProxyCounters#MAX_BYTES} for the proxy's counts, whose keys may be escaped the same way, and 16 KiB for the other members.
     * The route for {@link #POLL_PATH} must read at most this many bytes, answer {@code 413} for a longer body and {@code 400} when {@link AppliedState#fromJson} refuses the
     * {@code applied} member, and a body limit that applies to the other control calls must not apply to it (T-339).
     * A proxy never sends more: it omits a rules text above {@link #MAX_RULES_BYTES}, which only the hash then describes.
     */
    public static final int MAX_POLL_BODY_BYTES = 6 * MAX_RULES_BYTES + ProxyCounters.MAX_BYTES + 16 * 1024;

    private ControllerProtocol() {
    }

    /** The HTTP status of a membership result. */
    public static int status(Result result) {
        return result.outcome() == Outcome.OK ? 200 : 409;
    }

    /** The body of a membership result. */
    public static String body(Result result) {
        return "{\"outcome\":\"" + result.outcome().name() + "\",\"value\":" + result.value() + "}";
    }
}
