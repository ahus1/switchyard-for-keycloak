// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.streams.ReadStream;
import io.vertx.httpproxy.Body;
import io.vertx.httpproxy.ProxyContext;
import io.vertx.httpproxy.ProxyResponse;

/**
 * Sends a response of known length so that its last piece ends it, as {@code R-PRX-166} states.
 * vertx-http-proxy relays a body through a pipe that ends with an empty write, which HTTP/2 sends as a separate empty
 * {@code DATA} frame with {@code END_STREAM}; some clients then close the connection with a reset, which can leave a
 * stale connection-tracking entry.
 * Remove this class once vertx-http-proxy ends a response with its last piece, see
 * <a href="https://github.com/ahus1/switchyard-for-keycloak/issues/68">https://github.com/ahus1/switchyard-for-keycloak/issues/68</a>
 * and <a href="https://github.com/eclipse-vertx/vert.x/issues/6700">https://github.com/eclipse-vertx/vert.x/issues/6700</a>.
 */
final class ResponseRelay {

    private ResponseRelay() {
    }

    /** Sends the response of the context, or returns {@code null} when its length is unknown and Vert.x has to send it. */
    static Future<Void> send(ProxyContext context) {
        ProxyResponse response = context.response();
        Body body = response.getBody();
        if (body == null || body.length() < 0) {
            return null;
        }
        long length = body.length();
        HttpServerResponse out = context.request().proxiedRequest().response();
        out.setStatusCode(response.getStatusCode());
        if (response.getStatusMessage() != null) {
            out.setStatusMessage(response.getStatusMessage());
        }
        for (Map.Entry<String, String> header : response.headers()) {
            if (!header.getKey().equalsIgnoreCase("transfer-encoding") && !header.getKey().equalsIgnoreCase("content-length")) {
                out.headers().add(header.getKey(), header.getValue());
            }
        }
        if (!out.headers().contains(HttpHeaders.DATE)) {
            out.putHeader(HttpHeaders.DATE, DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC)));
        }
        out.putHeader(HttpHeaders.CONTENT_LENGTH, Long.toString(length));
        return new Transfer(body.stream(), out, length).start();
    }

    private static final class Transfer {
        private final ReadStream<Buffer> source;
        private final HttpServerResponse out;
        private final long length;
        private final Promise<Void> done = Promise.promise();
        private long written;
        private Future<Void> ended;

        Transfer(ReadStream<Buffer> source, HttpServerResponse out, long length) {
            this.source = source;
            this.out = out;
            this.length = length;
        }

        Future<Void> start() {
            out.exceptionHandler(this::fail);
            source.exceptionHandler(this::fail);
            source.handler(this::piece);
            source.endHandler(v -> {
                if (ended == null) {
                    ended = out.end();
                }
                ended.onComplete(done);
            });
            source.resume();
            return done.future();
        }

        private void piece(Buffer piece) {
            if (ended != null) {
                return;
            }
            written += piece.length();
            if (written >= length) {
                ended = out.end(piece);
                return;
            }
            out.write(piece);
            if (out.writeQueueFull()) {
                source.pause();
                out.drainHandler(v -> source.resume());
            }
        }

        private void fail(Throwable cause) {
            if (source instanceof HttpClientResponse upstream) {
                upstream.request().reset();
            }
            out.reset();
            done.tryFail(cause);
        }
    }
}
