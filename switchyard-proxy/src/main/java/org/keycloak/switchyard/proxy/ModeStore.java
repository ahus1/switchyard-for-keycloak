// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

/** Holds the cutover mode and changes it only by compare-and-set (C-10, C-12). */
public interface ModeStore {

    Mode current();

    /** Sets the mode to {@code next} only if it is still {@code expected}; returns whether it did. */
    boolean compareAndSet(Mode expected, Mode next);
}
