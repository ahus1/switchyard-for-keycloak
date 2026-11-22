// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Properties;

/** Names shared by capture and apply. */
public final class Switchyard {

    /** Provider ID of the event listener and of the apply endpoint (R-CFG-6). */
    public static final String PROVIDER_ID = "switchyard";

    /** {@code KeycloakSession} attribute set while an inbound batch is applied; capture skips such sessions (C-7). */
    public static final String MIRROR_INBOUND_APPLY = "MIRROR_INBOUND_APPLY";

    /** The extension's own version, from the build (R-STA-9). */
    public static final String VERSION = readVersion();

    private Switchyard() {
    }

    private static String readVersion() {
        try (InputStream in = Switchyard.class.getResourceAsStream("switchyard.properties")) {
            Properties properties = new Properties();
            if (in != null) {
                properties.load(in);
            }
            return properties.getProperty("version", "unknown");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
