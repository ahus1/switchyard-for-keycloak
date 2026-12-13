// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

class SandboxShutdownTest {

    @Test
    void containersStopTogetherAndTeardownWaitsForTheirRemoval() throws Exception {
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var stopped = new AtomicInteger();
        Runnable stop = () -> {
            started.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS), "container stop was not released");
                stopped.incrementAndGet();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        };
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var closing = executor.submit(() -> SwitchyardEnvironment.closeSandboxContainers(List.of(container(stop), container(stop))));
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS), "container stops did not overlap");
                assertFalse(closing.isDone(), "teardown returned before the containers were removed");
            } finally {
                release.countDown();
            }
            closing.get(10, TimeUnit.SECONDS);
            assertEquals(2, stopped.get());
        }
    }

    @Test
    void oneFailedRemovalDoesNotPreventTheOthers() {
        var stopped = new AtomicInteger();
        SwitchyardEnvironment.closeSandboxContainers(List.of(container(() -> {
            throw new IllegalStateException("simulated failure");
        }), container(stopped::incrementAndGet)));
        assertEquals(1, stopped.get());
    }

    private static GenericContainer<?> container(Runnable stop) {
        return new StubContainer(stop);
    }

    private static final class StubContainer extends GenericContainer<StubContainer> {
        private final Runnable stop;

        private StubContainer(Runnable stop) {
            super("unused:latest");
            this.stop = stop;
        }

        @Override
        public void stop() {
            stop.run();
        }
    }
}
