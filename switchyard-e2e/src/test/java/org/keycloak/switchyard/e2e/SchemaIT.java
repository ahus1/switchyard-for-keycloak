// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
 * Seeded rows survive a restart and a Keycloak upgrade, and the sleeping state survives an extension upgrade that recreates the outbox (A-101, R-SPI-87).
 * {@code -Dkeycloak.green.version} selects the Keycloak version of the upgrade.
 * Keycloak 26.6 and 26.7 change the database before the refusal; the test asserts what each minor does (KF-19, L-53).
 * {@code -Dkeycloak.blue.version} selects the version under test; the CI upgrade paths run it on each supported minor.
 */
class SchemaIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FRESH = "fresh";
    private static final String EXISTING = "existing";
    private static final String UPGRADE = "upgrade";
    private static final String EPOCH = "6f1c1a8e-0000-4000-8000-000000000001";
    private static final String OBLIGATION = "6f1c1a8e-0000-4000-8000-000000000002";
    private static final String GROUP = "6f1c1a8e-0000-4000-8000-000000000003";
    private static final String CUT = "6f1c1a8e-0000-4000-8000-000000000004";
    private static final String EXPORT = "/tmp/switchyard-update.sql";
    private static final List<String> ENTITIES = List.of("SwitchyardCutEntity", "SwitchyardCutMemberEntity", "SwitchyardDecisionFenceEntity", "SwitchyardDispatchEntity",
            "SwitchyardEpochGuardEntity", "SwitchyardKeyStripeEntity", "SwitchyardListedAttemptEntity", "SwitchyardObligationEntity", "SwitchyardOwnerEntity",
            "SwitchyardReceiptEntity", "SwitchyardReceiptListEntity", "SwitchyardReleaseEntity", "SwitchyardStateEntity");
    private static final int TABLES = 13;
    private static final int CHANGESETS = 17;
    private static final Map<String, Integer> FIXED_ROWS = Map.of("SwitchyardEpochGuardEntity", 64, "SwitchyardKeyStripeEntity", 256);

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
    private static CompletableFuture<Map<String, Step>> upgrades;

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
            statement.execute("CREATE DATABASE " + UPGRADE);
        }
        String base = settings.keycloakImage(version);
        String tag = E2eSettings.imageTag(version);
        ImageFromDockerfile plain = SwitchyardEnvironment.imageBuild("switchyard-schema-plain-e2e-" + tag)
                .withDockerfileFromBuilder(builder -> builder.from(base)
                        .run("/opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true"));
        ImageFromDockerfile extension = extension(settings, version, settings.spiJar(), "switchyard-schema-e2e-");
        upgrades = CompletableFuture.supplyAsync(() -> upgrades(settings, extension));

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

    /** What a step leaves in the database: every row of the extension's tables, its applied changesets, and the rows each entity loads. */
    private record Step(Map<String, List<String>> rows, List<String> changesets, JsonNode entities) {}

    /** Seeds a row in every table, then restarts, upgrades only Keycloak and upgrades only the sleeping extension. */
    private static Map<String, Step> upgrades(E2eSettings settings, ImageFromDockerfile extension) {
        try {
            String green = settings.greenVersion();
            ImageFromDockerfile greenExtension = extension(settings, green, settings.spiJar(), "switchyard-schema-e2e-");
            ImageFromDockerfile upgradedExtension = extension(settings, green, upgradedSpiJar(settings.spiJar()), "switchyard-schema-upgraded-e2e-");
            started(keycloak(extension, "seed", UPGRADE, Map.of())).stop();
            seed();
            Map<String, Step> steps = new LinkedHashMap<>();
            steps.put("seeded", new Step(rows(), changesets(), null));
            steps.put("restart", step(extension, "restart"));
            steps.put("keycloak-upgrade", step(greenExtension, "keycloak-upgrade"));
            sleep();
            // the running extension removes the ended cycle after the sleep, before the operator upgrades it
            steps.put("sleep", step(greenExtension, "sleep"));
            steps.put("extension-upgrade", step(upgradedExtension, "extension-upgrade"));
            steps.put("restart-after-upgrade", step(upgradedExtension, "restart-after-upgrade"));
            return steps;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Step step(ImageFromDockerfile image, String name) throws Exception {
        GenericContainer<?> container = started(keycloak(image, name, UPGRADE, Map.of()));
        JsonNode entities = node(container).admin().get("/master/switchyard-test/schema");
        container.stop();
        return new Step(rows(), changesets(), entities);
    }

    /**
     * One row in every table, with the generation and destination in the state, as a previous version left them; the cycle still records and its
     * group is a dead letter, so neither the removal of ended cycles at startup (R-SPI-85) nor the dispatch worker changes a row.
     */
    private static void seed() throws SQLException {
        try (Connection connection = connect(UPGRADE); Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO switchyard_state (id, generation, destination, capture_mode, route, decided_at, active_source, epoch,"
                    + " clone_marker, clone_marked_at, clone_verified, version) VALUES ('switchyard', 7, 'GREEN', 'RECORDING', 'PROXY', 1700000000000, 'BLUE', '" + EPOCH + "', '" + CUT + "', 1700000000000, true, 3)");
            statement.execute("INSERT INTO switchyard_outbox (obligation_id, source_cluster, epoch, realm_id, group_id, group_position, bucket, kind, owner_key,"
                    + " sealed_item, sealed_header, created_at) VALUES ('" + OBLIGATION + "', 'BLUE', '" + EPOCH + "', 'realm', '" + GROUP
                    + "', 0, 5, 'USER_UPSERT', 'u:user', 'item', 'header', 1700000000000)");
            statement.execute("INSERT INTO switchyard_dispatch (group_id, source_cluster, epoch, bucket, state, route, reason, version)"
                    + " VALUES ('" + GROUP + "', 'BLUE', '" + EPOCH + "', 5, 'DEAD_LETTER', 'PROXY', 'seeded', 0)");
            statement.execute("INSERT INTO switchyard_receipt (epoch, source_cluster, realm_id, obligation_id) VALUES ('" + EPOCH + "', 'GREEN', 'realm', '" + GROUP + "')");
            statement.execute("INSERT INTO switchyard_cut (cut_id, source_cluster, epoch, state, created_at) VALUES ('" + CUT + "', 'BLUE', '" + EPOCH + "', 'OPEN', 1700000000000)");
            statement.execute("INSERT INTO switchyard_cut_member (cut_id, obligation_id) VALUES ('" + CUT + "', '" + OBLIGATION + "')");
            statement.execute("INSERT INTO switchyard_owner (owner_key, obligation_id) VALUES ('u:user', '" + OBLIGATION + "')");
            statement.execute("INSERT INTO switchyard_receipt_list (epoch, source_cluster, realm_id, obligation_id, attempt_id, listed_obligation_id)"
                    + " VALUES ('" + EPOCH + "', 'GREEN', 'realm', '" + GROUP + "', '" + CUT + "', '" + OBLIGATION + "')");
            statement.execute("INSERT INTO switchyard_listed_attempt (epoch, realm_id, attempt_id, obligation_id, source_cluster, confirmed_obligation_id, owner_key)"
                    + " VALUES ('" + EPOCH + "', 'realm', '" + CUT + "', '" + GROUP + "', 'BLUE', '" + OBLIGATION + "', 'u:user')");
            statement.execute("INSERT INTO switchyard_release (obligation_id, source_cluster, epoch, realm_id, retired_at, due_at)"
                    + " VALUES ('" + OBLIGATION + "', 'BLUE', '" + EPOCH + "', 'realm', 1700000000000, 1700000000000)");
        }
    }

    /** Sleeps as the controller does before an extension upgrade, which ends the seeded cycle. */
    private static void sleep() throws SQLException {
        try (Connection connection = connect(UPGRADE); Statement statement = connection.createStatement()) {
            statement.execute("UPDATE switchyard_state SET capture_mode = 'SLEEPING', version = version + 1");
        }
    }

    /** Every row of each of the extension's tables, as sorted strings. */
    private static Map<String, List<String>> rows() throws SQLException {
        Map<String, List<String>> rows = new TreeMap<>();
        try (Connection connection = connect(UPGRADE); Statement statement = connection.createStatement()) {
            List<String> tables = new ArrayList<>();
            try (ResultSet result = statement.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND table_name LIKE 'switchyard\\_%'")) {
                while (result.next()) {
                    tables.add(result.getString(1));
                }
            }
            for (String table : tables) {
                List<String> values = new ArrayList<>();
                try (ResultSet result = statement.executeQuery("SELECT * FROM " + table)) {
                    int columns = result.getMetaData().getColumnCount();
                    while (result.next()) {
                        StringBuilder row = new StringBuilder();
                        for (int column = 1; column <= columns; column++) {
                            row.append(result.getMetaData().getColumnName(column)).append('=').append(result.getString(column)).append(' ');
                        }
                        values.add(row.toString().trim());
                    }
                }
                values.sort(null);
                rows.put(table, values);
            }
        }
        return rows;
    }

    private static List<String> changesets() throws SQLException {
        List<String> changesets = new ArrayList<>();
        try (Connection connection = connect(UPGRADE); Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT id, author, filename FROM databasechangelog_switchyard ORDER BY orderexecuted, id")) {
            while (result.next()) {
                changesets.add(result.getString(1) + " " + result.getString(2) + " " + result.getString(3));
            }
        }
        return changesets;
    }

    /** A copy of the extension whose next schema version drops and recreates the outbox, as an upgrade while sleeping may (A-101). */
    private static Path upgradedSpiJar(Path spiJar) throws IOException {
        Path jar = Path.of("target", "schema-it", "switchyard-spi-upgraded.jar");
        Files.createDirectories(jar.getParent());
        Files.copy(spiJar, jar, StandardCopyOption.REPLACE_EXISTING);
        try (FileSystem zip = FileSystems.newFileSystem(jar)) {
            String first = Files.readString(zip.getPath("META-INF/switchyard-changelog-1.xml"));
            Matcher outbox = Pattern.compile("(?s)<changeSet author=\"switchyard\" id=\"switchyard-1-outbox\">(.*?)</changeSet>").matcher(first);
            assertTrue(outbox.find(), "the outbox changeset");
            Matcher added = Pattern.compile("(?s)<addColumn tableName=\"SWITCHYARD_OUTBOX\">.*?</addColumn>").matcher(first);
            StringBuilder columns = new StringBuilder();
            while (added.find()) {
                columns.append(added.group()).append('\n');
            }
            Files.writeString(zip.getPath("META-INF/switchyard-changelog-upgrade.xml"), first.substring(0, first.indexOf("<changeSet"))
                    + "<changeSet author=\"switchyard\" id=\"switchyard-test-recreate-outbox\">\n<dropTable tableName=\"SWITCHYARD_OUTBOX\"/>"
                    + outbox.group(1) + columns + "</changeSet>\n</databaseChangeLog>\n");
            Path master = zip.getPath("META-INF/switchyard-changelog-master.xml");
            String include = "<include file=\"META-INF/switchyard-changelog-1.xml\"/>";
            Files.writeString(master, Files.readString(master).replace(include, include + "\n    <include file=\"META-INF/switchyard-changelog-upgrade.xml\"/>"));
        }
        return jar;
    }

    private static ImageFromDockerfile extension(E2eSettings settings, String keycloakVersion, Path spiJar, String prefix) {
        return SwitchyardEnvironment.imageBuild(prefix + E2eSettings.imageTag(keycloakVersion))
                .withFileFromPath("switchyard-e2e-providers.jar", settings.e2eProvidersJar())
                .withFileFromPath("switchyard-spi.jar", spiJar)
                .withDockerfileFromBuilder(builder -> {
                    builder.from(settings.keycloakImage(keycloakVersion))
                            .copy("switchyard-e2e-providers.jar", "/opt/keycloak/providers/")
                            .copy("switchyard-spi.jar", "/opt/keycloak/providers/");
                    if (E2eSettings.isNightly(keycloakVersion)) {
                        // the nightly build refuses a database that a release migrated, as in the Keycloak upgrade step, unless allowed
                        builder.env("KC_SPI_DATASTORE__LEGACY__ALLOW_MIGRATE_EXISTING_DATABASE_TO_SNAPSHOT", "true");
                    }
                    builder.env("PROBE_NODE", "build")
                            .run("/opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true");
                });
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
        FIXED_ROWS.forEach((entity, count) -> assertEquals((long) count, rows.get(entity).asLong(), entity));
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
            assertEquals("tables=" + TABLES + " changelog=true", afterManual);
        } else {
            assertEquals("tables=0 changelog=true", afterManual);
            String export = manualExport.toLowerCase(Locale.ROOT);
            assertTrue(export.contains("switchyard_outbox"), manualExport);
            assertTrue(export.contains("databasechangelog_switchyard"), manualExport);
        }
        assertSameSchema(keycloakOnly, keycloakOnlyAfterRefusals);
    }

    @Test
    void durableStateSurvivesRestartsAndUpgrades() throws Exception {
        Map<String, Step> steps = upgrades.get();
        Step seeded = steps.get("seeded");
        assertEquals(CHANGESETS, seeded.changesets().size(), seeded.changesets().toString());
        assertTrue(seeded.rows().values().stream().allMatch(rows -> !rows.isEmpty()), seeded.rows().toString());
        for (String name : List.of("restart", "keycloak-upgrade")) {
            Step step = steps.get(name);
            assertEquals(seeded.changesets(), step.changesets(), name + ": no changeset repeats");
            assertEquals(seeded.rows(), step.rows(), name + ": every seeded row survives");
            step.entities().properties().forEach(entity -> assertEquals((long) FIXED_ROWS.getOrDefault(entity.getKey(), 1),
                    entity.getValue().asLong(), name + ": " + entity.getKey()));
        }
        List<String> upgraded = new ArrayList<>(seeded.changesets());
        upgraded.add("switchyard-test-recreate-outbox switchyard META-INF/switchyard-changelog-upgrade.xml");
        // R-SPI-85: the sleep ends the cycle, whose rows go; the state, the decision fence and the stripes stay
        Map<String, List<String>> recreated = new TreeMap<>();
        seeded.rows().forEach((table, rows) -> recreated.put(table, List.of()));
        recreated.put("switchyard_decision_fence", seeded.rows().get("switchyard_decision_fence"));
        recreated.put("switchyard_epoch_guard", seeded.rows().get("switchyard_epoch_guard"));
        recreated.put("switchyard_key_stripe", seeded.rows().get("switchyard_key_stripe"));
        recreated.put("switchyard_state", seeded.rows().get("switchyard_state").stream()
                .map(row -> row.replace("capture_mode=RECORDING", "capture_mode=SLEEPING").replace("version=3", "version=4")).toList());
        Step slept = steps.get("sleep");
        assertEquals(seeded.changesets(), slept.changesets(), "sleep: no changeset repeats");
        assertEquals(recreated, slept.rows(), "sleep: the ended cycle is removed, the state stays");
        for (String name : List.of("extension-upgrade", "restart-after-upgrade")) {
            Step step = steps.get(name);
            assertEquals(upgraded, step.changesets(), name + ": only the new changeset runs, once");
            assertEquals(recreated, step.rows(), name + ": the state, generation and destination survive a recreated outbox");
            assertEquals(0, step.entities().get("SwitchyardObligationEntity").asLong(), name);
            assertEquals(1, step.entities().get("SwitchyardStateEntity").asLong(), name);
        }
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
            assertEquals(TABLES, count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name LIKE 'switchyard\\_%'"));
            assertEquals(CHANGESETS, count(statement, "SELECT COUNT(*) FROM databasechangelog_switchyard WHERE author = 'switchyard'"));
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
