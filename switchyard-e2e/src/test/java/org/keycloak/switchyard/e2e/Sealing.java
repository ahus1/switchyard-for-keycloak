// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.keycloak.switchyard.common.AssociatedData;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;

/**
 * Seals hand-built batches for the apply endpoint as a node does (R-SPI-66, R-WIRE-16), written apart from the SPI's cipher so the tests check it.
 */
final class Sealing {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    private Sealing() {
    }

    /**
     * A batch for the shared environment's realm in its current recording epoch, sealed with the key that both clusters share, as the outbox seals
     * it: a new attempt, and every item with an obligation of its own in the batch's one group, or none for a resync (R-WIRE-1, R-APL-36).
     */
    static SwitchyardBatch batch(ClusterName source, String sourceVersion, List<String> userIds, List<String> sessionIds, List<String> singleUseKeys,
            List<? extends SwitchyardPayload> payloads, Boolean resync, Boolean unguarded) {
        return batch(SharedEnvironment.get().secrets().encryptionKey(), SharedEnvironment.epoch(), source, sourceVersion, userIds, sessionIds,
                singleUseKeys, payloads, resync, unguarded);
    }

    static SwitchyardBatch batch(String base64Key, String epoch, ClusterName source, String sourceVersion, List<String> userIds, List<String> sessionIds,
            List<String> singleUseKeys, List<? extends SwitchyardPayload> payloads, Boolean resync, Boolean unguarded) {
        byte[] key = Base64.getDecoder().decode(base64Key);
        String keyId = keyId(key);
        boolean obligations = !Boolean.TRUE.equals(resync);
        UUID groupId = obligations ? UUID.randomUUID() : null;
        List<SwitchyardItem> items = payloads.stream()
                .map(payload -> seal(key, keyId, sourceVersion, payload, epoch, obligations ? UUID.randomUUID().toString() : null, groupId))
                .toList();
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, sourceVersion, keyId, SwitchyardEnvironment.REALM,
                System.currentTimeMillis(), userIds, sessionIds, singleUseKeys, items, resync, unguarded, epoch, UUID.randomUUID());
    }

    /**
     * A batch of a recording epoch as the outbox seals it (R-APL-36): every item carries its obligation and the batch's one group, bound to the epoch
     * by the associated data; {@code obligationIds} names them in item order, or is null for new ones.
     */
    static SwitchyardBatch protectedBatch(String base64Key, ClusterName source, String sourceVersion, List<String> userIds, List<String> sessionIds,
            String epoch, List<String> obligationIds, List<? extends SwitchyardPayload> payloads) {
        byte[] key = Base64.getDecoder().decode(base64Key);
        String keyId = keyId(key);
        UUID groupId = UUID.randomUUID();
        List<SwitchyardItem> items = new java.util.ArrayList<>();
        for (int i = 0; i < payloads.size(); i++) {
            String obligationId = obligationIds == null ? UUID.randomUUID().toString() : obligationIds.get(i);
            items.add(seal(key, keyId, sourceVersion, payloads.get(i), epoch, obligationId, groupId));
        }
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, sourceVersion, keyId, SwitchyardEnvironment.REALM,
                System.currentTimeMillis(), userIds, sessionIds, null, items, null, null, epoch, UUID.randomUUID());
    }

    /** D-108: the first 8 bytes of HMAC-SHA256 over the label, keyed with the key. */
    static String keyId(byte[] key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal("switchyard-key-id".getBytes(java.nio.charset.StandardCharsets.UTF_8)), 0, 8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static SwitchyardItem seal(byte[] key, String keyId, String sourceVersion, SwitchyardPayload payload, String epoch, String obligationId,
            UUID groupId) {
        SwitchyardItem clear = SwitchyardItem.of(payload, null, null, null, null);
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(AssociatedData.of(SwitchyardBatch.SCHEMA_VERSION, keyId, SwitchyardEnvironment.REALM, sourceVersion, epoch, clear.type(), obligationId, groupId, clear.clear()));
            byte[] body = cipher.doFinal(JSON.writerFor(SwitchyardPayload.class).writeValueAsBytes(payload));
            return new SwitchyardItem(clear.type(), clear.clear(), nonce, body, obligationId, groupId);
        } catch (GeneralSecurityException | JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
