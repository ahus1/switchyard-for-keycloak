// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Keycloak creates the extension's schema on a fresh database and on an existing one, refuses to start under the {@code validate} and
 * {@code manual} migration strategies, and leaves its own tables untouched (R-TST-41, R-SPI-112).
 * Keycloak 26.6 and 26.7 change the database before the refusal; the test asserts what each minor does (KF-19, L-53).
 * {@code -Dkeycloak.blue.version} selects the version under test; the CI upgrade paths run it on each supported minor.
 */
class SchemaIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FRESH = "fresh";
    private static final String EXISTING = "existing";
    private static final String EXPORT = "/tmp/switchyard-update.sql";
    private static final List<String> ENTITIES = List.of("SwitchyardCutEntity", "SwitchyardCutMemberEntity", "SwitchyardDispatchEntity",
            "SwitchyardEpochGuardEntity", "SwitchyardObligationEntity", "SwitchyardOutcomeEntity", "SwitchyardOwnerEntity", "SwitchyardReceiptEntity",
            "SwitchyardSplitMemberEntity", "SwitchyardStateEntity");

    private static final Network NETWORK = Network.newNetwork();
    private static final List<GenericContainer<?>> CONTAINERS = new ArrayList<>();
    private static Secrets secrets;
    private static PostgreSQLContainer database;
    private static Map<String, TreeSet<String>> keycloakOnly;
    private static String version;
    private static String validateLog;
    private static String afterValidate;
    private static String afterManual;
    private static String manualLog;
    private static String manualExport;
    private static Map<String, TreeSet<String>> keycloakOnlyAfterRefusals;
    private static KeycloakNode fresh;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> List.copyOf(CONTAINERS).stream()
            .filter(GenericContainer::isRunning)
            .map(container -> "=== " + container.getNetworkAliases() + "\n" + container.getLogs())
            .collect(Collectors.joining("\n")));

    @BeforeAll
    static void start() throws Exception {
        E2eSettings settings = E2eSettings.load();
        version = settings.blueVersion();
        secrets = Secrets.generate();
        database = new PostgreSQLContainer(DockerImageName.parse(settings.postgresImage()).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName("keycloak")
                .withUsername("keycloak")
                .withPassword(secrets.databasePassword())
                .withNetwork(NETWORK)
                .withNetworkAliases("db");
        CONTAINERS.add(database);
        database.start();
        try (Connection connection = connect("keycloak"); Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + FRESH);
            statement.execute("CREATE DATABASE " + EXISTING);
        }
        String base = settings.keycloakImage(version);
        String tag = E2eSettings.imageTag(version);
        ImageFromDockerfile plain = SwitchyardEnvironment.imageBuild("switchyard-schema-plain-e2e-" + tag)
                .withDockerfileFromBuilder(builder -> builder.from(base)
                        .run("/opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true"));
        ImageFromDockerfile extension = SwitchyardEnvironment.imageBuild("switchyard-schema-e2e-" + tag)
                .withFileFromPath("switchyard-e2e-providers.jar", settings.e2eProvidersJar())
                .withFileFromPath("switchyard-spi.jar", settings.spiJar())
                .withDockerfileFromBuilder(builder -> builder.from(base)
                        .copy("switchyard-e2e-providers.jar", "/opt/keycloak/providers/")
                        .copy("switchyard-spi.jar", "/opt/keycloak/providers/")
                        .env("PROBE_NODE", "build")
                        .run("/opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true"));

        CompletableFuture<KeycloakNode> freshStart = CompletableFuture.supplyAsync(() -> node(started(keycloak(extension, "fresh", FRESH, Map.of()))));
        // an existing database that a Keycloak without the extension initialized; the refusals leave it as it was
        GenericContainer<?> initializer = started(keycloak(plain, "plain", EXISTING, Map.of()));
        initializer.stop();
        keycloakOnly = keycloakSchema(EXISTING);
        validateLog = refused(extension, "validate", Map.of("KC_SPI_CONNECTIONS_JPA__QUARKUS__MIGRATION_STRATEGY", "validate"), "true");
        afterValidate = switchyardObjects(EXISTING);
        manualLog = refused(extension, "manual", Map.of("KC_SPI_CONNECTIONS_JPA__QUARKUS__MIGRATION_STRATEGY", "manual",
                "KC_SPI_CONNECTIONS_JPA__QUARKUS__MIGRATION_EXPORT", EXPORT), "cat " + EXPORT);
        afterManual = switchyardObjects(EXISTING);
        keycloakOnlyAfterRefusals = keycloakSchema(EXISTING);
        manualExport = manualLog.substring(manualLog.indexOf("EXPORT-BEGIN"));
        if (minor() == 6) {
            // 26.6 applied the changesets during the refusal, so the next start under manual finds the schema current (L-53)
            started(keycloak(extension, "manual-again", EXISTING, Map.of("KC_SPI_CONNECTIONS_JPA__QUARKUS__MIGRATION_STRATEGY", "manual"))).stop();
        }
        // the default strategy, update, creates the schema on the existing database
        started(keycloak(extension, "update", EXISTING, Map.of())).stop();
        fresh = freshStart.get();
    }

    @AfterAll
    static void stop() {
        for (int i = CONTAINERS.size() - 1; i >= 0; i--) {
            CONTAINERS.get(i).stop();
        }
        NETWORK.close();
    }

    @Test
    void freshDatabaseGetsTheSchemaAndKeycloakMapsTheEntities() throws Exception {
        assertSwitchyardSchema(FRESH);
        assertSameSchema(keycloakOnly, keycloakSchema(FRESH));

        JsonNode rows = fresh.admin().get("/master/switchyard-test/schema");
        assertEquals(ENTITIES, iterable(rows.fieldNames()));
        assertEquals(64, rows.get("SwitchyardEpochGuardEntity").asLong());
        assertEquals(0, rows.get("SwitchyardStateEntity").asLong(), "no generation is committed before the first publication");

        // larger than MySQL's 64 KB TEXT and BLOB, with characters outside the Basic Multilingual Plane
        String text = "ä€😀".repeat(20_000);
        HttpResponse<String> response = fresh.admin().send("POST", "/master/switchyard-test/schema/round-trip",
                MAPPER.writeValueAsString(Map.of("text", text)));
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(text, MAPPER.readTree(response.body()).get("text").asText());
    }

    @Test
    void validateAndManualRefuseToStart() {
        assertTrue(validateLog.contains("Database not up-to-date, please enable database migration"), validateLog);
        assertTrue(manualLog.contains("Database not up-to-date, please migrate database with " + EXPORT), manualLog);
        int minor = minor();
        // before 26.8.3, Keycloak creates the changelog table when it reads the changelog, without the database lock (KF-19, L-53)
        assertEquals(createsChangelogTable() ? "tables=0 changelog=true" : "tables=0 changelog=false", afterValidate);
        if (minor == 6) {
            // 26.6 applies the extension's changesets instead of exporting them, then still refuses (KF-19, L-53)
            assertEquals("tables=10 changelog=true", afterManual);
        } else {
            assertEquals("tables=0 changelog=true", afterManual);
            String export = manualExport.toLowerCase(Locale.ROOT);
            assertTrue(export.contains("switchyard_outbox"), manualExport);
            assertTrue(export.contains("databasechangelog_switchyard"), manualExport);
        }
        assertSameSchema(keycloakOnly, keycloakOnlyAfterRefusals);
    }

    @Test
    void existingDatabaseGetsTheSchemaWithoutChangingKeycloaksTables() throws SQLException {
        assertSwitchyardSchema(EXISTING);
        assertSameSchema(keycloakOnly, keycloakSchema(EXISTING));
    }

    private static int minor() {
        return Integer.parseInt(version.split("\\.")[1]);
    }

    private static boolean createsChangelogTable() {
        String[] parts = version.split("\\.");
        int minor = Integer.parseInt(parts[1]);
        return minor < 8 || minor == 8 && Integer.parseInt(parts[2]) < 3;
    }

    private static void assertSameSchema(Map<String, TreeSet<String>> expected, Map<String, TreeSet<String>> actual) {
        Map<String, String> differences = new TreeMap<>();
        expected.forEach((part, rows) -> {
            TreeSet<String> missing = new TreeSet<>(rows);
            missing.removeAll(actual.get(part));
            TreeSet<String> added = new TreeSet<>(actual.get(part));
            added.removeAll(rows);
            if (!missing.isEmpty() || !added.isEmpty()) {
                differences.put(part, "missing " + missing + ", added " + added);
            }
        });
        assertEquals(Map.of(), differences, "Keycloak's own schema is the same as without the extension");
    }

    private static void assertSwitchyardSchema(String name) throws SQLException {
        try (Connection connection = connect(name); Statement statement = connection.createStatement()) {
            assertEquals(10, count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name LIKE 'switchyard\\_%'"));
            assertEquals(10, count(statement, "SELECT COUNT(*) FROM databasechangelog_switchyard WHERE author = 'switchyard'"));
            // a large object outlives its deleted row and is not supported by every PostgreSQL-compatible database (keycloak/keycloak#55605)
            assertEquals(0, count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = 'public' AND data_type = 'oid' AND table_name LIKE '%switchyard%'"));
            assertEquals(2, count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'switchyard_outbox' AND data_type = 'text'"));
        }
    }

    /** The extension's tables and whether its changelog table exists, as {@code tables=N changelog=true|false}. */
    private static String switchyardObjects(String name) throws SQLException {
        try (Connection connection = connect(name); Statement statement = connection.createStatement()) {
            return "tables=" + count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name LIKE 'switchyard\\_%'")
                    + " changelog=" + (count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name = 'databasechangelog_switchyard'") == 1);
        }
    }

    /** Keycloak's own tables, columns, indexes and applied changesets, without the extension's and the test providers'. */
    private static Map<String, TreeSet<String>> keycloakSchema(String name) throws SQLException {
        Map<String, TreeSet<String>> schema = new TreeMap<>();
        try (Connection connection = connect(name); Statement statement = connection.createStatement()) {
            schema.put("columns", rows(statement, """
                    SELECT table_name, column_name, data_type, is_nullable, character_maximum_length, column_default FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name NOT LIKE '%switchyard%' AND table_name NOT LIKE 'probe\\_%'"""));
            schema.put("indexes", rows(statement, "SELECT tablename, indexname, indexdef FROM pg_indexes WHERE schemaname = 'public' AND tablename NOT LIKE '%switchyard%' AND tablename NOT LIKE 'probe\\_%'"));
            schema.put("changesets", rows(statement, "SELECT id, author, filename FROM databasechangelog"));
        }
        return schema;
    }

    private static TreeSet<String> rows(Statement statement, String sql) throws SQLException {
        TreeSet<String> rows = new TreeSet<>();
        try (ResultSet result = statement.executeQuery(sql)) {
            int columns = result.getMetaData().getColumnCount();
            while (result.next()) {
                StringBuilder row = new StringBuilder();
                for (int i = 1; i <= columns; i++) {
                    row.append(result.getString(i)).append('|');
                }
                rows.add(row.toString());
            }
        }
        return rows;
    }

    private static long count(Statement statement, String sql) throws SQLException {
        try (ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getLong(1);
        }
    }

    private static Connection connect(String name) throws SQLException {
        return DriverManager.getConnection(database.getJdbcUrl().replaceFirst("/keycloak(\\?|$)", "/" + name + "$1"), "keycloak", secrets.databasePassword());
    }

    private static KeycloakNode node(GenericContainer<?> container) {
        return new KeycloakNode("fresh", container, secrets.adminClientSecret());
    }

    private static GenericContainer<?> started(GenericContainer<?> container) {
        container.withCommand("start", "--optimized", "--verbose")
                .withExposedPorts(8080, 9000)
                .waitingFor(Wait.forHttp("/health/ready").forPort(9000).withStartupTimeout(Duration.ofMinutes(5)));
        container.start();
        return container;
    }

    /** Runs a start that Keycloak refuses, then a follow-up command in the same container; returns the log of both. */
    private static String refused(ImageFromDockerfile image, String name, Map<String, String> env, String then) {
        GenericContainer<?> container = keycloak(image, name, EXISTING, env)
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("/bin/bash", "-c"))
                .withCommand(new String[] {"/opt/keycloak/bin/kc.sh start --optimized --verbose; echo EXPORT-BEGIN; " + then + "; echo; echo REFUSED; sleep 600"})
                .waitingFor(Wait.forLogMessage("REFUSED\\n", 1).withStartupTimeout(Duration.ofMinutes(2)));
        container.start();
        String logs = container.getLogs();
        container.stop();
        return logs;
    }

    private static GenericContainer<?> keycloak(ImageFromDockerfile image, String name, String databaseName, Map<String, String> env) {
        GenericContainer<?> container = new GenericContainer<>(image)
                .withNetwork(NETWORK)
                .withNetworkAliases(name)
                .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", secrets.adminPassword())
                .withEnv("KC_BOOTSTRAP_ADMIN_CLIENT_ID", AdminClient.CLIENT_ID)
                .withEnv("KC_BOOTSTRAP_ADMIN_CLIENT_SECRET", secrets.adminClientSecret())
                .withEnv("KC_DB_URL", "jdbc:postgresql://db:5432/" + databaseName)
                .withEnv("KC_DB_USERNAME", "keycloak")
                .withEnv("KC_DB_PASSWORD", secrets.databasePassword())
                .withEnv("KC_HTTP_ENABLED", "true")
                .withEnv("KC_HOSTNAME_STRICT", "false")
                .withEnv("KC_SHUTDOWN_DELAY", "0")
                .withEnv("PROBE_NODE", name)
                // capture stays asleep; the extension's schema does not depend on a controller or peer answering
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER", "BLUE")
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__CONTROLLER_URL", "http://controller.invalid:9000")
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__PEER_URL", "http://peer.invalid:8080")
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__SECRET", secrets.switchyardSecret())
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY", secrets.encryptionKey())
                .withEnv(env)
                .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger("keycloak-" + name)));
        synchronized (CONTAINERS) {
            CONTAINERS.add(container);
        }
        return container;
    }

    private static List<String> iterable(java.util.Iterator<String> names) {
        List<String> list = new ArrayList<>();
        names.forEachRemaining(list::add);
        return list;
    }
}
