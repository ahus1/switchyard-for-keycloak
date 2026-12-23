// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;

/**
 * The plaintext of a spilled batch's record: its trace context, {@code traceparent} and {@code tracestate}, each with a length of two bytes and empty when
 * there is none, followed by the batch's JSON (R-TRC-7, D-232).
 */
final class SpillPayload {

    private static final W3CTraceContextPropagator PROPAGATOR = W3CTraceContextPropagator.getInstance();
    private static final List<String> FIELDS = List.of("traceparent", "tracestate");
    private static final TextMapGetter<Map<String, String>> GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier == null ? null : carrier.get(key);
        }
    };

    /** The decoded payload: the context to deliver under, and where the batch's JSON starts. */
    record Decoded(Context context, int jsonOffset) {
    }

    private SpillPayload() {
    }

    /** The trace headers of {@code context}, taken under the store's lock when the batch is handed to the writer. */
    static Map<String, String> headers(Context context) {
        Map<String, String> headers = new HashMap<>();
        if (context != null) {
            PROPAGATOR.inject(context, headers, Map::put);
        }
        return headers;
    }

    static byte[] encode(Map<String, String> headers, byte[] json) {
        byte[][] fields = new byte[FIELDS.size()][];
        int size = json.length;
        for (int i = 0; i < fields.length; i++) {
            String value = headers.getOrDefault(FIELDS.get(i), "");
            fields[i] = value.getBytes(StandardCharsets.US_ASCII);
            if (fields[i].length > 0xFFFF) {
                fields[i] = new byte[0];
            }
            size += 2 + fields[i].length;
        }
        ByteBuffer buffer = ByteBuffer.allocate(size);
        for (byte[] field : fields) {
            buffer.putShort((short) field.length).put(field);
        }
        return buffer.put(json).array();
    }

    static Decoded decode(byte[] payload) {
        ByteBuffer buffer = ByteBuffer.wrap(payload);
        Map<String, String> headers = new HashMap<>();
        for (String name : FIELDS) {
            int length = Short.toUnsignedInt(buffer.getShort());
            byte[] value = new byte[length];
            buffer.get(value);
            if (length > 0) {
                headers.put(name, new String(value, StandardCharsets.US_ASCII));
            }
        }
        return new Decoded(context(headers), buffer.position());
    }

    /** The context of the trace headers that {@link #headers(Context)} took. */
    static Context context(Map<String, String> headers) {
        return headers.isEmpty() ? Context.root() : PROPAGATOR.extract(Context.root(), headers, GETTER);
    }
}
