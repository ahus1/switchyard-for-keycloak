// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.LoggerFactory;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * The container environment shared by the end-to-end tests and the developer sandbox (D-3, R-SBX-1).
 * <p>
 * It starts a PostgreSQL database and {@code OLD} on a private network, clones the {@code OLD} database on request, and
 * starts {@code NEW} on the clone.
 */
public final class SwitchyardEnvironment implements AutoCloseable {

    public static final String REALM = "switchyard";
    public static final String USERNAME = "alice";
    public static final String CLIENT_ID = "switchyard-app";
    public static final String REDIRECT_URI = "https://app.example/callback";

    private static final String DATABASE = "keycloak";
    private static final String DUMP = "/tmp/keycloak.dump";

    private final E2eSettings settings;
    private final Secrets secrets;
    private final String publicUrl;
    private final String ingestionUrl;
    private final Network network = Network.newNetwork();
    private final List<GenericContainer<?>> containers = new ArrayList<>();

    private PostgreSQLContainer oldDatabase;
    private PostgreSQLContainer newDatabase;
    private KeycloakNode oldNode;
    private KeycloakNode newNode;

    private SwitchyardEnvironment(E2eSettings settings, Secrets secrets, String publicUrl, String ingestionUrl) {
        this.settings = settings;
        this.secrets = secrets;
        this.publicUrl = publicUrl;
        this.ingestionUrl = ingestionUrl;
    }

    /**
     * Starts the database for {@code OLD} and {@code OLD} with the test realm.
     *
     * @param publicUrl    the URL users see, used as {@code --hostname} of both clusters (A-4)
     * @param ingestionUrl where the SPI of both clusters sends its batches, as seen from the containers
     */
    public static SwitchyardEnvironment start(String publicUrl, String ingestionUrl) {
        SwitchyardEnvironment environment = new SwitchyardEnvironment(E2eSettings.load(), Secrets.generate(), publicUrl, ingestionUrl);
        try {
            environment.oldDatabase = environment.startDatabase("db-old");
            environment.oldNode = environment.startKeycloak("OLD", environment.settings.keycloakOldVersion(), "db-old", true);
            return environment;
        } catch (RuntimeException e) {
            environment.close();
            throw e;
        }
    }

    public Secrets secrets() {
        return secrets;
    }

    public String publicUrl() {
        return publicUrl;
    }

    public KeycloakNode oldNode() {
        return oldNode;
    }

    public KeycloakNode newNode() {
        return newNode;
    }

    /**
     * Copies the {@code OLD} database into a second PostgreSQL container with {@code pg_dump} and {@code pg_restore}.
     */
    public void cloneOldDatabase() {
        if (newDatabase != null) {
            throw new IllegalStateException("The database was already cloned");
        }
        exec(oldDatabase, "pg_dump", "-Fc", "-U", DATABASE, "-f", DUMP, DATABASE);
        byte[] dump = oldDatabase.copyFileFromContainer(DUMP, InputStream::readAllBytes);
        newDatabase = startDatabase("db-new");
        newDatabase.copyFileToContainer(Transferable.of(dump), DUMP);
        exec(newDatabase, "pg_restore", "-U", DATABASE, "-d", DATABASE, "--no-owner", DUMP);
    }

    /**
     * Runs a query on the {@code OLD} database and returns its rows without headers, one per line.
     * Tests use it for data that the admin API does not return, such as stored password hashes.
     */
    public List<String> queryOldDatabase(String sql) {
        return exec(oldDatabase, "psql", "-U", DATABASE, "-d", DATABASE, "-At", "-c", sql).lines().toList();
    }

    /**
     * Starts {@code NEW} on the cloned database; it migrates the database on startup.
     */
    public KeycloakNode startNew() {
        if (newDatabase == null) {
            throw new IllegalStateException("Clone the OLD database first");
        }
        newNode = startKeycloak("NEW", settings.keycloakNewVersion(), "db-new", false);
        return newNode;
    }

    private PostgreSQLContainer startDatabase(String alias) {
        PostgreSQLContainer database = new PostgreSQLContainer(DockerImageName.parse(settings.postgresImage()).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName(DATABASE)
                .withUsername(DATABASE)
                .withPassword(secrets.databasePassword())
                .withNetwork(network)
                .withNetworkAliases(alias);
        containers.add(database);
        database.start();
        return database;
    }

    private KeycloakNode startKeycloak(String name, String version, String databaseAlias, boolean importRealm) {
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse("quay.io/keycloak/keycloak:" + version))
                .withNetwork(network)
                .withNetworkAliases("kc-" + name.toLowerCase())
                .withCopyFileToContainer(MountableFile.forHostPath(settings.spiJar()), "/opt/keycloak/providers/switchyard-spi.jar")
                .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", secrets.adminPassword())
                .withEnv("KC_DB", "postgres")
                .withEnv("KC_DB_URL", "jdbc:postgresql://" + databaseAlias + ":5432/" + DATABASE)
                .withEnv("KC_DB_USERNAME", DATABASE)
                .withEnv("KC_DB_PASSWORD", secrets.databasePassword())
                .withEnv("KC_HOSTNAME", publicUrl)
                .withEnv("KC_HTTP_ENABLED", "true")
                .withEnv("KC_HEALTH_ENABLED", "true")
                .withEnv("KC_PROXY_HEADERS", "forwarded")
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER", name)
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__INGESTION_URL", ingestionUrl)
                .withEnv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__SECRET", secrets.switchyardSecret())
                // D-11: time offset endpoint for tests; it has no authentication
                .withCopyFileToContainer(MountableFile.forHostPath(settings.timeOffsetProvider(version)),
                        "/opt/keycloak/providers/keycloak-test-framework-remote-providers.jar")
                .withExposedPorts(8080, 9000)
                .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger("keycloak-" + name)).withSeparateOutputStreams())
                .waitingFor(Wait.forHttp("/health/ready").forPort(9000).withStartupTimeout(Duration.ofMinutes(5)));
        if (importRealm) {
            String realm = readResource("/realm-test.json")
                    .replace("@USER_PASSWORD@", secrets.userPassword())
                    .replace("@CLIENT_SECRET@", secrets.clientSecret());
            container.withCopyToContainer(Transferable.of(realm), "/opt/keycloak/data/import/realm-test.json")
                    .withCommand("start", "--import-realm");
        } else {
            container.withCommand("start");
        }
        containers.add(container);
        container.start();
        return new KeycloakNode(name, version, container, secrets.adminPassword());
    }

    private static String exec(GenericContainer<?> container, String... command) {
        try {
            Container.ExecResult result = container.execInContainer(command);
            if (result.getExitCode() != 0) {
                throw new IllegalStateException(String.join(" ", command) + " failed with " + result.getExitCode() + ": " + result.getStderr());
            }
            return result.getStdout();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String readResource(String name) {
        try (InputStream in = SwitchyardEnvironment.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        for (int i = containers.size() - 1; i >= 0; i--) {
            try {
                containers.get(i).stop();
            } catch (RuntimeException e) {
                LoggerFactory.getLogger(SwitchyardEnvironment.class).warn("Unable to stop container", e);
            }
        }
        network.close();
    }
}
