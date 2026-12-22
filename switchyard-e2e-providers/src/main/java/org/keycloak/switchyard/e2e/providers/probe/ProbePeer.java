// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers.probe;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * A receiver that stands in for the other cluster of the staged direct delivery (T-419): it records the users of each batch and holds
 * requests while a test holds it, so the test sees how many sends run at once and which wait.
 */
final class ProbePeer {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Object LOCK = new Object();
    private static final List<Request> HELD = new ArrayList<>();
    private static final List<List<String>> ARRIVALS = new ArrayList<>();
    private static boolean holding;
    private static long delayMillis;
    private static int active;
    private static int peak;

    private static final class Request {
        final List<String> users;
        boolean released;

        Request(List<String> users) {
            this.users = users;
        }
    }

    private ProbePeer() {
    }

    static void configure(boolean hold, long delay) {
        synchronized (LOCK) {
            holding = hold;
            delayMillis = delay;
            ARRIVALS.clear();
            peak = active;
            if (!hold) {
                releaseAll();
            }
        }
    }

    /** Receives a batch: holds it while holding, then delays it; returns once the test lets it pass. */
    static void receive(byte[] body) throws Exception {
        TreeSet<String> users = new TreeSet<>();
        for (JsonNode item : MAPPER.readTree(body).path("items")) {
            JsonNode user = item.path("clear").path("userId");
            if (user.isTextual()) {
                users.add(user.asText());
            }
        }
        Request request = new Request(List.copyOf(users));
        long delay;
        synchronized (LOCK) {
            ARRIVALS.add(request.users);
            active++;
            peak = Math.max(peak, active);
            if (holding) {
                HELD.add(request);
            }
            try {
                while (holding && !request.released) {
                    LOCK.wait();
                }
            } finally {
                HELD.remove(request);
            }
            delay = delayMillis;
        }
        try {
            if (delay > 0) {
                Thread.sleep(delay);
            }
        } finally {
            synchronized (LOCK) {
                active--;
            }
        }
    }

    /** Lets the oldest held request for {@code user} pass; returns whether one was held. */
    static boolean release(String user) {
        synchronized (LOCK) {
            Request held = HELD.stream().filter(request -> request.users.contains(user)).findFirst().orElse(null);
            if (held == null) {
                return false;
            }
            HELD.remove(held);
            held.released = true;
            LOCK.notifyAll();
            return true;
        }
    }

    private static void releaseAll() {
        HELD.forEach(request -> request.released = true);
        HELD.clear();
        LOCK.notifyAll();
    }

    static Map<String, Object> state() {
        synchronized (LOCK) {
            Map<String, Object> state = new LinkedHashMap<>();
            state.put("active", active);
            state.put("peak", peak);
            state.put("held", HELD.stream().map(request -> request.users).toList());
            state.put("arrivals", List.copyOf(ARRIVALS));
            return state;
        }
    }
}
