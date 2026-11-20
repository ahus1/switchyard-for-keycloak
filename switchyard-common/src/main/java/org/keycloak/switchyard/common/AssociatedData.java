// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * The authenticated data of an encrypted item: the batch's schema version, key ID, realm and source version with the item's type and clear fields (R-WIRE-16, D-106).
 * Built from typed values, length-prefixed UTF-8 in a fixed order after a label, so the JSON serialization of a batch does not change it.
 */
public final class AssociatedData {

    static final String LABEL = "switchyard-item-1";

    private AssociatedData() {
    }

    public static byte[] of(SwitchyardBatch batch, String type, ClearFields clear) {
        return of(batch.schemaVersion(), batch.keyId(), batch.realm(), batch.sourceVersion(), type, clear);
    }

    public static byte[] of(int schemaVersion, String keyId, String realm, String sourceVersion, String type, ClearFields clear) {
        Writer out = new Writer();
        out.string(LABEL);
        out.string(Integer.toString(schemaVersion));
        out.string(keyId);
        out.string(realm);
        out.string(sourceVersion);
        out.string(type);
        if (clear == null) {
            clear = ClearFields.NONE;
        }
        out.string(clear.userId());
        out.string(clear.sessionId());
        out.string(clear.offline() == null ? null : clear.offline().toString());
        out.list(clear.clientIds());
        out.string(clear.clientId());
        out.string(clear.keyHash());
        out.string(clear.expiry() == null ? null : clear.expiry().toString());
        out.string(clear.tokenId());
        out.string(clear.eventId());
        out.string(clear.eventType());
        out.string(clear.time() == null ? null : clear.time().toString());
        return out.bytes.toByteArray();
    }

    private static final class Writer {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        /** A length of -1 marks {@code null}, so a missing value differs from an empty one. */
        void string(String value) {
            if (value == null) {
                length(-1);
                return;
            }
            byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
            length(utf8.length);
            bytes.writeBytes(utf8);
        }

        void list(List<String> values) {
            if (values == null) {
                length(-1);
                return;
            }
            length(values.size());
            values.forEach(this::string);
        }

        private void length(int length) {
            bytes.write(length >>> 24);
            bytes.write(length >>> 16);
            bytes.write(length >>> 8);
            bytes.write(length);
        }
    }
}
