// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.AssociatedData;
import org.keycloak.switchyard.common.ClearFields;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CredentialSnapshot;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.ItemCipher.AuthenticationException;
import org.keycloak.switchyard.spi.ItemCipher.Sealed;

class ItemCipherTest {

    private static final SecretKey KEY = key(1);
    private static final ClearFields CLEAR = new ClearFields("user-1", "session-1", false, List.of("app"), null, null, null, null, null, null, null);
    private static final byte[] BODY = "{\"secretData\":\"the-password-hash\"}".getBytes(StandardCharsets.UTF_8);

    private static SecretKey key(int seed) {
        byte[] bytes = new byte[ItemCipher.KEY_BYTES];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (seed * 31 + i);
        }
        return new SecretKeySpec(bytes, "AES");
    }

    private static byte[] aad(ClearFields clear) {
        return AssociatedData.of(9, ItemCipher.keyId(KEY), "switchyard", "26.6.4", "SESSION_SYNC", clear);
    }

    @Test
    void roundTripWithAFreshNonceEachTime() throws Exception {
        ItemCipher cipher = new ItemCipher(KEY);
        Sealed first = cipher.encrypt(BODY, aad(CLEAR));
        Sealed second = cipher.encrypt(BODY, aad(CLEAR));
        assertEquals(12, first.nonce().length);
        assertFalse(new String(first.body(), StandardCharsets.ISO_8859_1).contains("the-password-hash"), "the body is encrypted");
        assertFalse(java.util.Arrays.equals(first.nonce(), second.nonce()), "a fresh nonce");
        assertArrayEquals(BODY, cipher.decrypt(first, aad(CLEAR)));
        assertArrayEquals(BODY, cipher.decrypt(second, aad(CLEAR)));
    }

    @Test
    void tamperedBodyNonceClearFieldOrAuthenticatedDataFails() {
        ItemCipher cipher = new ItemCipher(KEY);
        Sealed sealed = cipher.encrypt(BODY, aad(CLEAR));

        byte[] body = sealed.body().clone();
        body[0] ^= 1;
        assertThrows(AuthenticationException.class, () -> cipher.decrypt(new Sealed(sealed.nonce(), body), aad(CLEAR)));

        byte[] nonce = sealed.nonce().clone();
        nonce[0] ^= 1;
        assertThrows(AuthenticationException.class, () -> cipher.decrypt(new Sealed(nonce, sealed.body()), aad(CLEAR)));
        assertThrows(AuthenticationException.class, () -> cipher.decrypt(new Sealed(new byte[0], sealed.body()), aad(CLEAR)));

        ClearFields otherUser = new ClearFields("user-2", "session-1", false, List.of("app"), null, null, null, null, null, null, null);
        assertThrows(AuthenticationException.class, () -> cipher.decrypt(sealed, aad(otherUser)));
        ClearFields online = new ClearFields("user-1", "session-1", null, List.of("app"), null, null, null, null, null, null, null);
        assertThrows(AuthenticationException.class, () -> cipher.decrypt(sealed, aad(online)), "a missing value differs from false");

        byte[] otherRealm = AssociatedData.of(9, ItemCipher.keyId(KEY), "master", "26.6.4", "SESSION_SYNC", CLEAR);
        assertThrows(AuthenticationException.class, () -> cipher.decrypt(sealed, otherRealm));
        byte[] otherType = AssociatedData.of(9, ItemCipher.keyId(KEY), "switchyard", "26.6.4", "SESSION_LOGOUT", CLEAR);
        assertThrows(AuthenticationException.class, () -> cipher.decrypt(sealed, otherType));
        byte[] otherSchema = AssociatedData.of(10, ItemCipher.keyId(KEY), "switchyard", "26.6.4", "SESSION_SYNC", CLEAR);
        assertThrows(AuthenticationException.class, () -> cipher.decrypt(sealed, otherSchema));
    }

    @Test
    void anotherKeyFails() {
        Sealed sealed = new ItemCipher(KEY).encrypt(BODY, aad(CLEAR));
        assertThrows(AuthenticationException.class, () -> new ItemCipher(key(2)).decrypt(sealed, aad(CLEAR)));
    }

    /** D-108: the first 8 bytes of HMAC-SHA256 over the label with the key, stable and distinct per key. */
    @Test
    void keyIdNamesTheKeyWithoutRevealingIt() throws Exception {
        String id = ItemCipher.keyId(KEY);
        assertTrue(id.matches("[0-9a-f]{16}"), id);
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY.getEncoded(), "HmacSHA256"));
        assertEquals(HexFormat.of().formatHex(mac.doFinal("switchyard-key-id".getBytes(StandardCharsets.UTF_8)), 0, 8), id);
        assertEquals(id, ItemCipher.keyId(key(1)));
        assertNotEquals(id, ItemCipher.keyId(key(2)));
    }

    /** R-CFG-4: no message names the key. */
    @Test
    void noKeyInMessages() {
        ItemCipher cipher = new ItemCipher(KEY);
        String base64 = Base64.getEncoder().encodeToString(KEY.getEncoded());
        String hex = HexFormat.of().formatHex(KEY.getEncoded());
        Sealed sealed = cipher.encrypt(BODY, aad(CLEAR));
        AuthenticationException failed = assertThrows(AuthenticationException.class, () -> new ItemCipher(key(2)).decrypt(sealed, aad(CLEAR)));
        String shortKey = base64.substring(0, 40);
        IllegalArgumentException malformed = assertThrows(IllegalArgumentException.class, () -> ItemCipher.parseKey(shortKey));
        IllegalArgumentException notBase64 = assertThrows(IllegalArgumentException.class, () -> ItemCipher.parseKey(base64 + "!"));
        for (String message : List.of(cipher.toString(), failed.getMessage(), malformed.getMessage(), notBase64.getMessage())) {
            assertFalse(message.contains(base64) || message.contains(shortKey) || message.contains(hex), message);
        }
        assertArrayEquals(KEY.getEncoded(), ItemCipher.parseKey(base64).getEncoded());
    }

    private static SwitchyardBatch batch(String keyId, String realm, SwitchyardItem... items) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", keyId, realm, 1L, List.of(), null, null,
                List.of(items), null, null);
    }

    private static SwitchyardItem sealRaw(ItemCipher cipher, String type, ClearFields clear, String body) {
        Sealed sealed = cipher.encrypt(body.getBytes(StandardCharsets.UTF_8),
                AssociatedData.of(SwitchyardBatch.SCHEMA_VERSION, cipher.keyId(), "switchyard", "26.6.4", type, clear));
        return new SwitchyardItem(type, clear, Base64.getEncoder().encodeToString(sealed.nonce()), Base64.getEncoder().encodeToString(sealed.body()));
    }

    // R-SPI-66, R-APL-22, R-PRX-41: the item as the proxy receives and queues it shows neither the hash nor the username
    @Test
    void sealedPayloadOpensWithItsTypeAndClearFieldsAndHidesTheRest() throws Exception {
        ItemCipher cipher = new ItemCipher(KEY);
        UserUpsert upsert = new UserUpsert("user-1", "alice", null, null, null, null, true, 1L, List.of(), 0, null, null, null,
                List.of(new CredentialSnapshot("c1", "password", null, 1L, "the-password-hash", "{}")), null, null, null, null, null, null, null, null);

        SwitchyardItem item = cipher.seal(SwitchyardBatch.SCHEMA_VERSION, "switchyard", "26.6.4", upsert);

        assertEquals("USER_UPSERT", item.type());
        assertEquals(ClearFields.of(upsert), item.clear());
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(item);
        String body = new String(Base64.getDecoder().decode(item.body()), StandardCharsets.ISO_8859_1);
        for (String text : List.of(json, body, item.toString())) {
            assertFalse(text.contains("alice") || text.contains("the-password-hash"), text);
        }
        assertEquals(upsert, cipher.open(batch(cipher.keyId(), "switchyard", item), item));
    }

    // R-APL-23, D-107
    @Test
    void openFailsForAnotherKeyHeaderOrClearFieldsAndNamesTheType() {
        ItemCipher cipher = new ItemCipher(KEY);
        SessionLogout logout = new SessionLogout("session-1", "user-1", true);
        SwitchyardItem item = cipher.seal(SwitchyardBatch.SCHEMA_VERSION, "switchyard", "26.6.4", logout);

        AuthenticationException otherKey = assertThrows(AuthenticationException.class,
                () -> new ItemCipher(key(2)).open(batch(cipher.keyId(), "switchyard", item), item));
        assertTrue(otherKey.getMessage().contains(cipher.keyId()), otherKey.getMessage());
        assertThrows(AuthenticationException.class, () -> new ItemCipher(key(2)).open(batch(new ItemCipher(key(2)).keyId(), "switchyard", item), item));
        assertThrows(AuthenticationException.class, () -> cipher.open(batch(cipher.keyId(), "other", item), item), "another realm");
        SwitchyardItem moved = new SwitchyardItem(item.type(), ClearFields.of(new SessionLogout("session-2", "user-1", true)), item.nonce(), item.body());
        assertThrows(AuthenticationException.class, () -> cipher.open(batch(cipher.keyId(), "switchyard", moved), moved), "another session");
        SwitchyardItem noBody = new SwitchyardItem(item.type(), item.clear(), item.nonce(), "not base64!");
        assertThrows(AuthenticationException.class, () -> cipher.open(batch(cipher.keyId(), "switchyard", noBody), noBody));

        // authentic, but the sender's clear fields do not match its body
        SwitchyardItem lying = sealRaw(cipher, "SESSION_LOGOUT", ClearFields.of(new SessionLogout("session-2", "user-1", true)),
                "{\"type\":\"SESSION_LOGOUT\",\"sessionId\":\"session-1\",\"userId\":\"user-1\",\"offline\":true}");
        assertThrows(AuthenticationException.class, () -> cipher.open(batch(cipher.keyId(), "switchyard", lying), lying));
        SwitchyardItem otherType = sealRaw(cipher, "USER_LOGOUT", ClearFields.of(logout),
                "{\"type\":\"SESSION_LOGOUT\",\"sessionId\":\"session-1\",\"userId\":\"user-1\",\"offline\":true}");
        assertThrows(AuthenticationException.class, () -> cipher.open(batch(cipher.keyId(), "switchyard", otherType), otherType));

        SwitchyardItem future = sealRaw(cipher, "USER_MERGE", ClearFields.NONE, "{\"type\":\"USER_MERGE\",\"userId\":\"user-1\"}");
        ItemCipher.UnknownTypeException unknown = assertThrows(ItemCipher.UnknownTypeException.class,
                () -> cipher.open(batch(cipher.keyId(), "switchyard", future), future));
        assertEquals("unknown item type USER_MERGE", unknown.getMessage());
    }
}
