// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.awaitility.Awaitility.await;

import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import io.vertx.core.Vertx;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.routing.RoutingDecisions;

/** What a test needs to have a batch admitted by the ingest endpoint as the extension's dispatch would (R-ING-7, R-ING-9, R-ING-10). */
public final class TestIngest {

    private TestIngest() {
    }

    /** Adds the headers of a dispatch: an accept-by deadline a minute ahead and the current ID of the queue toward the source's peer. */
    public static HttpRequest.Builder admitted(HttpRequest.Builder request, SwitchyardEventStore store, ClusterName source) {
        return request.header(WireHeaders.ACCEPT_BY, String.valueOf(System.currentTimeMillis() + 60_000)).header(WireHeaders.QUEUE_ID, store.queueId(source.peer()));
    }

    /** Waits until the controller established a recording epoch, from the stub clusters a test runs, and returns it. */
    public static String epoch(RoutingDecisions decisions) {
        return await("the controller established a recording epoch").atMost(Duration.ofSeconds(10))
                .until(decisions::establishedEpoch, epoch -> epoch != null);
    }

    /**
     * Has the controller establish the recording epoch {@link FakeDecisions#EPOCH} from stub clusters on the given ports, unless it holds one, and stops them
     * again, so that batches are admitted but not delivered; the controller keeps the established epoch while the clusters do not answer.
     * A controller that established another decision before keeps it, so a test that needs an epoch runs in a profile of its own.
     */
    public static String establish(RoutingDecisions decisions, ReadinessMonitor readiness, int bluePort, int greenPort) throws Exception {
        String established = decisions.establishedEpoch();
        if (established != null) {
            return established;
        }
        Vertx vertx = Vertx.vertx();
        try {
            new FakeCluster(vertx, ClusterName.BLUE, bluePort, CaptureState.RECORDING, true).start();
            new FakeCluster(vertx, ClusterName.GREEN, greenPort, CaptureState.RECORDING, true).start();
            established = await("the controller established a recording epoch, holding " + decisions.committed()).atMost(Duration.ofSeconds(10))
                    .until(decisions::establishedEpoch, epoch -> epoch != null);
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
        await("the stub clusters no longer ready").atMost(Duration.ofSeconds(10))
                .until(() -> !readiness.isReady(ClusterName.BLUE) && !readiness.isReady(ClusterName.GREEN));
        return established;
    }
}
