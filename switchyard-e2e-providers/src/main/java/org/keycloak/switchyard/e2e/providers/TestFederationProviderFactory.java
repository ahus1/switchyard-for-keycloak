// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers;

import java.util.List;

import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.provider.ProviderConfigurationBuilder;
import org.keycloak.storage.UserStorageProviderFactory;

/**
 * A user federation without import whose users and passwords come from the component's configuration, one
 * {@code username:password} entry each (D-118).
 */
public final class TestFederationProviderFactory implements UserStorageProviderFactory<TestFederationProvider> {

    public static final String ID = "switchyard-test-federation";
    public static final String USERS = "users";

    @Override
    public TestFederationProvider create(KeycloakSession session, ComponentModel model) {
        return new TestFederationProvider(session, model);
    }

    @Override
    public String getId() {
        return ID;
    }

    @Override
    public String getHelpText() {
        return "Users without import for Switchyard's end-to-end tests";
    }

    @Override
    public List<ProviderConfigProperty> getConfigProperties() {
        return ProviderConfigurationBuilder.create()
                .property().name(USERS).label("Users").helpText("One username:password entry per user")
                .type(ProviderConfigProperty.MULTIVALUED_STRING_TYPE).add()
                .build();
    }
}
