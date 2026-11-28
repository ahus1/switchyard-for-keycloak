// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** Constant-time check of the shared secret in an {@code Authorization: Bearer} header (R-CFG-4). */
@Startup
@ApplicationScoped
public class BearerAuth {

    private static final String PREFIX = "Bearer ";

    private final byte[] secret;

    @Inject
    public BearerAuth(SwitchyardConfig config) {
        this(config.secret());
    }

    public BearerAuth(String secret) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        if (this.secret.length < SwitchyardConfig.MIN_SECRET_BYTES) {
            throw new IllegalStateException("switchyard.secret must be at least " + SwitchyardConfig.MIN_SECRET_BYTES
                    + " bytes in UTF-8; the proxy refuses to start with a shorter secret");
        }
    }

    public boolean matches(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            return false;
        }
        byte[] presented = authorizationHeader.substring(PREFIX.length()).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(secret, presented);
    }
}
