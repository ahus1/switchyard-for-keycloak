// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.state.DesiredState;
import org.keycloak.switchyard.proxy.state.LocalAdmission;
import org.keycloak.switchyard.proxy.state.ProxyMembership;
import org.keycloak.switchyard.proxy.state.ProxySnapshot;

/**
 * A stand-in for a proxy of the cutover tests: it registers with the controller's membership, applies the controller's desired state like a poll would,
 * admits requests through its own {@link LocalAdmission} and reports its counts, so the controller sees the requests in flight that a real proxy reports.
 */
final class TestProxy implements AutoCloseable {

    private final LocalAdmission admission = new LocalAdmission(System::nanoTime);
    private final ProxyMembership membership;
    private final DesiredStates desired;
    private final String id;
    private final String incarnation;
    private final long session;
    private final long registration;
    private final AtomicLong samples = new AtomicLong();
    private final Thread poller;
    private volatile boolean running = true;

    TestProxy(ProxyMembership membership, DesiredStates desired, String id) {
        this.membership = membership;
        this.desired = desired;
        this.id = id + "-" + java.util.UUID.randomUUID();
        this.incarnation = id + "-" + java.util.UUID.randomUUID();
        long counter = membership.issueCounter(this.id, incarnation, 0).value();
        var registered = membership.register(this.id, incarnation, counter);
        assertTrue(registered.ok(), registered.toString());
        this.registration = registered.value();
        this.session = membership.openSession(this.id, incarnation).value();
        poll();
        this.poller = new Thread(() -> {
            while (running) {
                try {
                    poll();
                } catch (RuntimeException e) {
                    e.printStackTrace();
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "test-proxy-" + id);
        poller.setDaemon(true);
        poller.start();
    }

    /** Admits a request under the applied snapshot and reports it at once; the next poll reports its release. */
    LocalAdmission.Admission<ProxySnapshot> admit(LocalAdmission.Router router) {
        var held = admission.admit(router);
        poll();
        return held;
    }

    long inFlight(ClusterName cluster) {
        return admission.inFlight(cluster);
    }

    LocalAdmission admission() {
        return admission;
    }

    private synchronized void poll() {
        DesiredState state = desired.current();
        ProxySnapshot applied = admission.snapshot();
        if (applied == null || applied.version() != state.version() || applied.closing() != state.closing()) {
            long now = System.nanoTime();
            Long deadline = state.remainingDrainMs() == null ? null : now + state.remainingDrainMs() * 1_000_000;
            admission.publish(new ProxySnapshot(state.version(), state.controllerVersion(), state.mode(), state.closing(), state.captureState(), state.frozen(),
                    state.rulesHash(), state.rules(), false, deadline, null, state.rulesRevision()), (previous, next) -> {
                    });
        }
        var reading = admission.sample(false);
        membership.report(id, incarnation, session, samples.incrementAndGet(), reading.appliedVersion(), reading.applied(), reading.inFlight());
    }

    @Override
    public void close() {
        running = false;
        poller.interrupt();
        membership.depart(this.id, incarnation, registration);
    }
}
