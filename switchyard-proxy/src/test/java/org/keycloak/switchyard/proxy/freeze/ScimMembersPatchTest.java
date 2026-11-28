// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class ScimMembersPatchTest {

    private static boolean open(String json) {
        return ScimMembersPatch.isMembersOnly(json.getBytes(StandardCharsets.UTF_8), null);
    }

    private static String ops(String... operations) {
        return "{\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:PatchOp\"],\"Operations\":[" + String.join(",", operations) + "]}";
    }

    @Test
    void membersPathsAreOpen() {
        assertTrue(open(ops("{\"op\":\"add\",\"path\":\"members\",\"value\":[{\"value\":\"u1\"}]}")));
        assertTrue(open(ops("{\"op\":\"remove\",\"path\":\"urn:ietf:params:scim:schemas:core:2.0:Group:members\"}")));
        assertTrue(open(ops("{\"op\":\"remove\",\"path\":\"members[value eq \\\"u1\\\"]\"}")));
        assertTrue(open(ops("{\"op\":\"replace\",\"path\":\"members.value\",\"value\":\"u1\"}")));
        assertTrue(open(ops("{\"op\":\"add\",\"path\":\"MEMBERS\",\"value\":[]}", "{\"op\":\"remove\",\"path\":\"URN:IETF:PARAMS:SCIM:SCHEMAS:CORE:2.0:GROUP:Members[value eq \\\"u2\\\"]\"}")));
    }

    @Test
    void valueObjectWithOnlyMembersIsOpen() {
        assertTrue(open(ops("{\"op\":\"add\",\"value\":{\"members\":[{\"value\":\"u1\"}]}}")));
        assertTrue(open(ops("{\"op\":\"add\",\"value\":{\"Members\":[]}}")));
    }

    @Test
    void otherChangesAreFrozen() {
        assertFalse(open(ops("{\"op\":\"replace\",\"path\":\"displayName\",\"value\":\"new\"}")));
        assertFalse(open(ops("{\"op\":\"add\",\"path\":\"members\",\"value\":[]}", "{\"op\":\"replace\",\"path\":\"displayName\",\"value\":\"x\"}")));
        assertFalse(open(ops("{\"op\":\"add\",\"value\":{\"members\":[],\"displayName\":\"x\"}}")));
        assertFalse(open(ops("{\"op\":\"add\",\"value\":{\"displayName\":\"x\"}}")));
        assertFalse(open(ops("{\"op\":\"add\",\"value\":[]}")));
        assertFalse(open(ops("{\"op\":\"add\",\"path\":\"membersOf\"}")));
        assertFalse(open(ops("{\"op\":\"add\",\"path\":\"urn:example:Other:members\"}")));
        assertFalse(open(ops("{\"op\":\"add\",\"path\":5}")));
    }

    @Test
    void noOperationsIsFrozen() {
        assertFalse(open(ops()));
        assertFalse(open("{}"));
        assertFalse(open("[]"));
    }

    @Test
    void largeCompressedOrUnparsableBodyIsFrozen() {
        String body = ops("{\"op\":\"add\",\"path\":\"members\",\"value\":[]}");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        assertTrue(ScimMembersPatch.isMembersOnly(bytes, "identity"));
        assertFalse(ScimMembersPatch.isMembersOnly(bytes, "gzip"));

        StringBuilder large = new StringBuilder(body.substring(0, body.length() - 2));
        large.append(" ".repeat(ScimMembersPatch.MAX_BODY_BYTES)).append("]}");
        assertFalse(ScimMembersPatch.isMembersOnly(large.toString().getBytes(StandardCharsets.UTF_8), null));

        assertFalse(open("{\"Operations\":[{\"op\":\"add\",\"path\":\"members\""));
        assertFalse(open("not json"));
        assertFalse(open(""));
        assertFalse(open("{\"Operations\":[{\"op\":\"add\",\"path\":\"members\",\"path\":\"displayName\"}]}"));
        assertFalse(ScimMembersPatch.isMembersOnly(null, null));
    }
}
