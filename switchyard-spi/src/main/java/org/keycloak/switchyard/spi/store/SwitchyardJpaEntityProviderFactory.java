// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import java.util.List;

import org.keycloak.Config;
import org.keycloak.connections.jpa.entityprovider.JpaEntityProvider;
import org.keycloak.connections.jpa.entityprovider.JpaEntityProviderFactory;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.switchyardforkeycloak.spi.store.SwitchyardCutEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardCutMemberEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardDecisionFenceEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardDispatchEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardEpochGuardEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardKeyStripeEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardListedAttemptEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardObligationEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardOwnerEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReceiptEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReceiptListEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReleaseEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardStateEntity;

/**
 * Supplies the extension's own tables and their Liquibase changelog, which Keycloak applies at startup with its migration strategy and records in
 * {@code DATABASECHANGELOG_SWITCHYARD} (R-SPI-112).
 * Keycloak 26.6 and 26.7 map a provider's entities only outside {@code org.keycloak}, so they live in {@code org.switchyardforkeycloak.spi.store} (D-367).
 */
public final class SwitchyardJpaEntityProviderFactory implements JpaEntityProviderFactory, JpaEntityProvider {

    public static final String ID = "switchyard";
    /** Never move or rename: Liquibase identifies a changeset by its ID, author and this file's path. */
    public static final String CHANGELOG = "META-INF/switchyard-changelog-master.xml";

    public static final List<Class<?>> ENTITIES = List.of(SwitchyardStateEntity.class, SwitchyardEpochGuardEntity.class, SwitchyardObligationEntity.class,
            SwitchyardDispatchEntity.class, SwitchyardReceiptEntity.class, SwitchyardCutEntity.class, SwitchyardCutMemberEntity.class,
            SwitchyardOwnerEntity.class, SwitchyardDecisionFenceEntity.class, SwitchyardReceiptListEntity.class, SwitchyardListedAttemptEntity.class,
            SwitchyardReleaseEntity.class, SwitchyardKeyStripeEntity.class);

    @Override
    public JpaEntityProvider create(KeycloakSession session) {
        return this;
    }

    @Override
    public List<Class<?>> getEntities() {
        return ENTITIES;
    }

    @Override
    public String getChangelogLocation() {
        return CHANGELOG;
    }

    @Override
    public String getFactoryId() {
        return ID;
    }

    @Override
    public String getId() {
        return ID;
    }

    @Override
    public void init(Config.Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
    }

    @Override
    public void close() {
    }
}
