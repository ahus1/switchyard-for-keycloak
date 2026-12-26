// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e.providers.probe;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.keycloak.common.Version;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.spi.ItemCipher;
import org.keycloak.switchyard.spi.capture.DirectDelivery;
import org.keycloak.switchyard.spi.capture.GroupDispatch;
import org.keycloak.switchyard.spi.capture.Guard;
import org.keycloak.switchyard.spi.capture.KeycloakDispatch;
import org.keycloak.switchyard.spi.capture.ObligationCounter;
import org.keycloak.switchyard.spi.store.DispatchStore;

/**
 * Runs the extension's staged direct delivery (T-419) on the probe's capture, sending each attempt to a test's receiver, until T-432 wires it
 * into the extension.
 */
final class ProbeDelivery {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static DirectDelivery delivery;

    private ProbeDelivery() {
    }

    /** Starts a delivery with {@code slots} workers, scanning every {@code tickMillis}, that sends to {@code peerUrl}; replaces a running one. */
    static synchronized void start(KeycloakSessionFactory factory, String peerUrl, int slots, long tickMillis, long sendMillis) {
        stop();
        ClusterName source = ClusterName.valueOf(System.getenv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER"));
        ItemCipher cipher = new ItemCipher(ItemCipher.parseKey(System.getenv("KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY")));
        GroupDispatch.Settings settings = new GroupDispatch.Settings(source, Version.VERSION, 30_000, 1_000, 16, Duration.ofHours(1).toMillis(), 60_000,
                GroupDispatch.Budget.live(Duration.ofMillis(sendMillis)), GroupDispatch.Budget.relay(Duration.ofMillis(sendMillis)));
        Guard guard = new Guard();
        GroupDispatch dispatch = new GroupDispatch(settings, cipher, ProbeCapture::view, () -> null, route -> 0L, KeycloakDispatch.transactions(factory),
                (realmId, users, sessions, deadlineMillis, work) -> {
                    // each worker's own session; it opens transactions only inside the guard
                    try (KeycloakSession origin = factory.create()) {
                        return KeycloakDispatch.guarded(guard, origin, System::currentTimeMillis).run(realmId, users, sessions, deadlineMillis, work);
                    }
                }, (origin, route, batch, deadline, timeoutMillis, expectedQueue, traceparents) -> send(URI.create(peerUrl), batch, timeoutMillis), System::currentTimeMillis, point -> {
                }, () -> () -> {
                }, new ObligationCounter(UUID.randomUUID()));
        DirectDelivery.Settings defaults = DirectDelivery.Settings.defaults();
        delivery = DirectDelivery.start(new DirectDelivery.Settings(slots, defaults.pageSize(), defaults.pages(), defaults.wakeMillis(), tickMillis,
                defaults.deferMillis(), defaults.shutdownMillis()), (start, limit) -> {
                    CaptureRecord view = ProbeCapture.view();
                    if (view == null) {
                        return List.of();
                    }
                    return KeycloakModelUtils.runJobInTransactionWithResult(factory, session -> {
                        EntityManager em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
                        return DispatchStore.candidates(em, source, view.recordingEpoch(), start, System.currentTimeMillis(), limit);
                    });
                }, group -> dispatch.attempt(group, GroupDispatch.Origin.RELAY), "probe-direct-delivery");
        ProbeCapture.capture().onCommitted(delivery::signal);
    }

    static synchronized void stop() {
        if (delivery != null) {
            ProbeCapture.capture().onCommitted(() -> {
            });
            delivery.close();
            delivery = null;
        }
    }

    static synchronized Map<String, Integer> counters() {
        return delivery == null ? Map.of() : Map.of("active", delivery.active(), "peak", delivery.peak(), "attempted", delivery.attempted());
    }

    private static GroupDispatch.Answer send(URI peer, Object batch, long timeoutMillis) {
        try {
            HttpRequest request = HttpRequest.newBuilder(peer)
                    .timeout(Duration.ofMillis(Math.max(1, timeoutMillis)))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(MAPPER.writeValueAsBytes(batch)))
                    .build();
            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() / 100 == 2 ? new GroupDispatch.Answer(response.statusCode(), DeliveryOutcome.APPLIED, null, null, true, null, null)
                    : new GroupDispatch.Answer(response.statusCode(), null, null, "the receiver responded " + response.statusCode(), true, null, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return GroupDispatch.Answer.none("interrupted");
        } catch (Exception e) {
            return GroupDispatch.Answer.none(e.toString());
        }
    }
}
