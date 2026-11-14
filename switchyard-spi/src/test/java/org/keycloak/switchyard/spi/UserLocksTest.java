// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class UserLocksTest {

    @Test
    void overlappingUserSetsNeitherDeadlockNorOverlap() throws Exception {
        UserLocks locks = new UserLocks(8);
        List<String> users = List.of("a", "b", "c", "d", "e", "f", "g", "h", "i", "j");
        Map<String, AtomicInteger> inside = new ConcurrentHashMap<>();
        users.forEach(u -> inside.put(u, new AtomicInteger()));
        AtomicInteger overlaps = new AtomicInteger();
        List<CompletableFuture<Void>> runs = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(16)) {
            for (int i = 0; i < 400; i++) {
                runs.add(CompletableFuture.runAsync(() -> {
                    List<String> shuffled = new ArrayList<>(users);
                    Collections.shuffle(shuffled);
                    List<String> batchUsers = shuffled.subList(0, 1 + ThreadLocalRandom.current().nextInt(4));
                    UserLocks.Held held = locks.acquire(batchUsers, Duration.ofSeconds(30));
                    assertFalse(held.timedOut());
                    batchUsers.forEach(u -> {
                        if (inside.get(u).incrementAndGet() > 1) {
                            overlaps.incrementAndGet();
                        }
                    });
                    Thread.yield();
                    batchUsers.forEach(u -> inside.get(u).decrementAndGet());
                    held.release();
                }, executor));
            }
            CompletableFuture.allOf(runs.toArray(CompletableFuture[]::new)).get(20, TimeUnit.SECONDS);
        }
        assertEquals(0, overlaps.get());
        assertEquals(0, locks.timeouts());
    }

    @Test
    void anotherThreadCanRelease() throws Exception {
        UserLocks locks = new UserLocks();
        UserLocks.Held held = locks.acquire(List.of("u1"), Duration.ofSeconds(1));

        CompletableFuture.runAsync(held::release).get(5, TimeUnit.SECONDS);

        assertFalse(locks.acquire(List.of("u1"), Duration.ofMillis(100)).timedOut());
    }

    @Test
    void proceedsAfterTimeoutAndCountsIt() {
        UserLocks locks = new UserLocks();
        UserLocks.Held first = locks.acquire(List.of("u1"), Duration.ofSeconds(1));

        long start = System.nanoTime();
        UserLocks.Held second = locks.acquire(List.of("u1"), Duration.ofMillis(100));
        long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertTrue(second.timedOut());
        assertTrue(waitedMillis >= 90 && waitedMillis < 2000, "waited " + waitedMillis + " ms");
        assertEquals(1, locks.timeouts());
    }

    @Test
    void releasingTwiceFreesTheLockOnce() {
        UserLocks locks = new UserLocks();
        UserLocks.Held first = locks.acquire(List.of("u1"), Duration.ofSeconds(1));
        first.release();
        first.release();

        assertFalse(locks.acquire(List.of("u1"), Duration.ofMillis(50)).timedOut());
        assertTrue(locks.acquire(List.of("u1"), Duration.ofMillis(50)).timedOut());
    }
}
