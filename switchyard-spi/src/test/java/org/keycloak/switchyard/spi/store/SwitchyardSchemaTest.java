// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.switchyardforkeycloak.spi.store.Buckets;
import org.switchyardforkeycloak.spi.store.SwitchyardKeyStripeEntity;

/** The changelog creates exactly the tables and delivery indexes the entities map; the end-to-end {@code SchemaIT} runs it inside Keycloak. */
class SwitchyardSchemaTest {

    @Test
    void entitiesValidateAgainstTheChangelog() throws Exception {
        String url = "jdbc:h2:mem:schema-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (Connection connection = DriverManager.getConnection(url)) {
            migrate(connection);

            Configuration configuration = new Configuration().setProperty("hibernate.connection.url", url)
                    .setProperty("hibernate.hbm2ddl.auto", "validate");
            SwitchyardJpaEntityProviderFactory.ENTITIES.forEach(configuration::addAnnotatedClass);
            configuration.addResource("org/keycloak/switchyard/spi/store/lob-orm.xml");
            try (SessionFactory factory = configuration.buildSessionFactory()) {
                assertEquals(SwitchyardJpaEntityProviderFactory.ENTITIES.size(), factory.getMetamodel().getEntities().size());
            }

            try (Statement statement = connection.createStatement();
                    ResultSet stripes = statement.executeQuery("SELECT COUNT(*), MIN(STRIPE), MAX(STRIPE) FROM SWITCHYARD_EPOCH_GUARD")) {
                stripes.next();
                assertEquals(Buckets.COUNT, stripes.getInt(1));
                assertEquals(0, stripes.getInt(2));
                assertEquals(Buckets.COUNT - 1, stripes.getInt(3));
            }
            try (Statement statement = connection.createStatement();
                    ResultSet stripes = statement.executeQuery("SELECT COUNT(*), MIN(STRIPE), MAX(STRIPE) FROM SWITCHYARD_KEY_STRIPE")) {
                stripes.next();
                assertEquals(SwitchyardKeyStripeEntity.COUNT, stripes.getInt(1));
                assertEquals(0, stripes.getInt(2));
                assertEquals(SwitchyardKeyStripeEntity.COUNT - 1, stripes.getInt(3));
            }
            assertEquals(Map.of("SWITCHYARD_OUTBOX", Set.of("PK_SWITCHYARD_OUTBOX", "IDX_SWITCHYARD_OUTBOX_GROUP", "IDX_SWITCHYARD_OUTBOX_OLDEST"),
                    "SWITCHYARD_DISPATCH", Set.of("PK_SWITCHYARD_DISPATCH", "IDX_SWITCHYARD_DISPATCH_DUE", "IDX_SWITCHYARD_DISPATCH_CUT"), "SWITCHYARD_RECEIPT",
                    Set.of("PK_SWITCHYARD_RECEIPT"), "SWITCHYARD_RECEIPT_LIST", Set.of("PK_SWITCHYARD_RECEIPT_LIST", "IDX_SWITCHYARD_RECEIPT_LISTED"), "SWITCHYARD_LISTED_ATTEMPT",
                    Set.of("PK_SWITCHYARD_LISTED_ATTEMPT", "IDX_SWITCHYARD_LISTED_OBL"), "SWITCHYARD_RELEASE",
                    Set.of("PK_SWITCHYARD_RELEASE", "IDX_SWITCHYARD_RELEASE_DUE")), deliveryIndexes(connection));
        }
    }

    @Test
    void namesFitOracleLimits() throws Exception {
        String url = "jdbc:h2:mem:names-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (Connection connection = DriverManager.getConnection(url)) {
            migrate(connection);
            try (Statement statement = connection.createStatement(); ResultSet names = statement.executeQuery("""
                    SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = 'PUBLIC'
                    UNION SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = 'PUBLIC'
                    UNION SELECT INDEX_NAME FROM INFORMATION_SCHEMA.INDEXES WHERE TABLE_SCHEMA = 'PUBLIC'""")) {
                while (names.next()) {
                    String name = names.getString(1);
                    assertTrue(name.length() <= 30, name);
                }
            }
        }
    }

    @Test
    void bucketIsStableAndInRange() {
        assertEquals(Math.floorMod("group".hashCode(), 64), Buckets.of("group"));
        for (int i = 0; i < 1000; i++) {
            short bucket = Buckets.of(UUID.randomUUID().toString());
            assertTrue(bucket >= 0 && bucket < Buckets.COUNT);
        }
    }

    private static void migrate(Connection connection) throws Exception {
        var database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
        database.setDatabaseChangeLogTableName("DATABASECHANGELOG_SWITCHYARD");
        database.setDatabaseChangeLogLockTableName("DATABASECHANGELOGLOCK_SWITCHYARD");
        new Liquibase(SwitchyardJpaEntityProviderFactory.CHANGELOG, new ClassLoaderResourceAccessor(), database).update("");
    }

    private static Map<String, Set<String>> deliveryIndexes(Connection connection) throws Exception {
        Map<String, Set<String>> indexes = new HashMap<>();
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("""
                SELECT TABLE_NAME, INDEX_NAME FROM INFORMATION_SCHEMA.INDEXES
                WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_NAME IN ('SWITCHYARD_OUTBOX', 'SWITCHYARD_DISPATCH', 'SWITCHYARD_RECEIPT',
                'SWITCHYARD_RECEIPT_LIST', 'SWITCHYARD_LISTED_ATTEMPT', 'SWITCHYARD_RELEASE')""")) {
            while (rows.next()) {
                indexes.computeIfAbsent(rows.getString(1), t -> new TreeSet<>()).add(primaryKeyAsPk(rows.getString(1), rows.getString(2)));
            }
        }
        return indexes;
    }

    /** H2 names a primary key's index itself, which other databases name after the constraint. */
    private static String primaryKeyAsPk(String table, String index) {
        return index.startsWith("PRIMARY_KEY_") ? "PK_" + table : index.replaceAll("_INDEX_.*$", "");
    }
}
