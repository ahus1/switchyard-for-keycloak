// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.nio.charset.StandardCharsets;

/** Stand-ins for an item's nonce and encrypted body, which the proxy never reads. */
public final class TestBodies {

    public static final byte[] NONCE = bytes("nonce");
    public static final byte[] BODY = bytes("body");

    private TestBodies() {
    }

    public static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
