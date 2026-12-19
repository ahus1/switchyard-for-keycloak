// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

/** The controller's pending polls are woken once when the shutdown starts, and a poll that races it is woken or told, never left waiting (R-PRX-145). */
class ControllerShutdownTest {

    @Test
    void aPendingPollIsWokenOnceAndAnUnregisteredOneNot() {
        ControllerShutdown shutdown = new ControllerShutdown();
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        ControllerShutdown.Waiter gone = second::incrementAndGet;
        assertTrue(shutdown.register(first::incrementAndGet));
        assertTrue(shutdown.register(gone));
        shutdown.unregister(gone);
        assertFalse(shutdown.stopping());

        shutdown.begin();
        shutdown.begin();

        assertTrue(shutdown.stopping());
        assertEquals(1, first.get());
        assertEquals(0, second.get());
    }

    @Test
    void aPollThatArrivesAfterTheStartIsNotRegisteredSoItsCallerAnswersAtOnce() {
        ControllerShutdown shutdown = new ControllerShutdown();
        shutdown.begin();
        AtomicInteger woken = new AtomicInteger();
        assertFalse(shutdown.register(woken::incrementAndGet));
        assertEquals(0, woken.get());
    }

    @Test
    void aWaiterThatFailsToWakeDoesNotStopTheOthers() {
        ControllerShutdown shutdown = new ControllerShutdown();
        AtomicInteger woken = new AtomicInteger();
        shutdown.register(() -> {
            throw new IllegalStateException("its context is gone");
        });
        shutdown.register(woken::incrementAndGet);
        shutdown.begin();
        assertEquals(1, woken.get());
    }

    @RepeatedTest(200)
    void everyPollThatRacesTheStartIsWokenOrRefusedExactlyOnce() throws Exception {
        ControllerShutdown shutdown = new ControllerShutdown();
        int polls = 8;
        AtomicInteger wakes = new AtomicInteger();
        AtomicInteger answeredAtOnce = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(polls + 1);
        try {
            List<java.util.concurrent.Future<?>> running = new ArrayList<>();
            for (int i = 0; i < polls; i++) {
                running.add(pool.submit(() -> {
                    go.await();
                    if (!shutdown.register(wakes::incrementAndGet)) {
                        answeredAtOnce.incrementAndGet();
                    }
                    return null;
                }));
            }
            running.add(pool.submit(() -> {
                go.await();
                shutdown.begin();
                return null;
            }));
            go.countDown();
            for (var f : running) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(polls, wakes.get() + answeredAtOnce.get());
    }
}
