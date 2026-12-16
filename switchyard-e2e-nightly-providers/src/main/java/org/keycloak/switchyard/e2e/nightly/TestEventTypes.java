// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.nightly;

import java.util.Set;

import org.keycloak.events.EventType;
import org.keycloak.events.EventTypeProviderFactory;

public final class TestEventTypes implements EventTypeProviderFactory {

    public enum Type implements EventType {
        SWITCHYARD_TEST_EVENT;

        @Override
        public boolean isSaveByDefault() {
            return true;
        }
    }

    @Override
    public String getId() {
        return "switchyard-test-events";
    }

    @Override
    public Set<? extends EventType> getEventTypes() {
        return Set.of(Type.SWITCHYARD_TEST_EVENT);
    }
}
