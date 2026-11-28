// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import io.quarkus.runtime.Startup;
import io.smallrye.config.ConfigMapping.NamingStrategy;
import io.smallrye.config.ConfigMappingInterface;
import io.smallrye.config.ConfigMappingInterface.Property;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.SmallRyeConfig;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * Refuses the start when a property {@code switchyard.*} or a variable {@code SWITCHYARD_*} maps to no option, and names the closest option or
 * the replacement of a removed one (R-CFG-9). SmallRye's own check is off ({@code quarkus.config.mapping.validate-unknown=false}), because it
 * names no closest option and skips the environment.
 */
@Startup
@ApplicationScoped
public class UnknownOptions {

    static final String PREFIX = "switchyard.";
    static final String ENV_PREFIX = "SWITCHYARD_";

    /** Options a release removed, with what replaces them. */
    static final Map<String, String> REMOVED = Map.of(
            "switchyard.clusters.blue.management-url", "readiness comes from the capture report of the extension on the cluster's URL, switchyard.clusters.blue.url",
            "switchyard.clusters.green.management-url", "readiness comes from the capture report of the extension on the cluster's URL, switchyard.clusters.green.url",
            "switchyard.trusted-proxy-headers", "it is renamed switchyard.proxy-headers");

    private static final Pattern PROFILE = Pattern.compile("^%[^.]+\\.");
    private static final Pattern INDEX = Pattern.compile("\\[\\d+]$");
    // the variables that Kubernetes sets for a Service named switchyard or switchyard-*, such as SWITCHYARD_PROXY_SERVICE_HOST
    private static final Pattern SERVICE_LINK = Pattern.compile(
            "^SWITCHYARD(_[A-Z0-9_]+)?_(SERVICE_HOST|SERVICE_PORT(_[A-Z0-9_]+)?|PORT(_\\d+_(TCP|UDP|SCTP)(_PROTO|_PORT|_ADDR)?)?)$");

    public UnknownOptions() {
        SmallRyeConfig config = ConfigProvider.getConfig().unwrap(SmallRyeConfig.class);
        Set<String> properties = new TreeSet<>();
        for (var source : config.getConfigSources()) {
            if (!(source instanceof EnvConfigSource)) {
                properties.addAll(source.getPropertyNames());
            }
        }
        List<String> problems = check(properties, System.getenv().keySet(), validNames());
        if (!problems.isEmpty()) {
            throw new IllegalStateException("The proxy refuses to start with unknown options: " + String.join("; ", problems));
        }
    }

    /** The names of all options of {@link SwitchyardConfig}. */
    static Set<String> validNames() {
        Set<String> names = new TreeSet<>();
        collect("switchyard", ConfigMappingInterface.getConfigurationInterface(SwitchyardConfig.class), names);
        return names;
    }

    private static void collect(String prefix, ConfigMappingInterface type, Set<String> names) {
        for (Property property : type.getProperties()) {
            if (property.isDefaultMethod()) {
                continue;
            }
            String name = prefix + "." + property.getPropertyName(NamingStrategy.KEBAB_CASE);
            if (property.isGroup()) {
                collect(name, property.asGroup().getGroupType(), names);
            } else {
                names.add(name);
            }
        }
    }

    static String envName(String name) {
        return name.replaceAll("[^A-Za-z0-9]", "_").toUpperCase(Locale.ROOT);
    }

    /** One message per unknown property or variable; properties must not include those that come from the environment. */
    static List<String> check(Set<String> propertyNames, Set<String> environmentNames, Set<String> valid) {
        List<String> problems = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : propertyNames) {
            String name = INDEX.matcher(PROFILE.matcher(raw).replaceFirst("")).replaceFirst("");
            if (!name.startsWith(PREFIX) || valid.contains(name) || !seen.add(name)) {
                continue;
            }
            problems.add(REMOVED.containsKey(name)
                    ? "The option " + name + " was removed; " + REMOVED.get(name)
                    : "Unknown option " + name + "; did you mean " + closest(name, valid) + "?");
        }
        Set<String> validEnv = new TreeSet<>();
        valid.forEach(name -> validEnv.add(envName(name)));
        for (String name : new TreeSet<>(environmentNames)) {
            if (!name.startsWith(ENV_PREFIX) || validEnv.contains(name) || SERVICE_LINK.matcher(name).matches()) {
                continue;
            }
            var removed = REMOVED.entrySet().stream().filter(e -> envName(e.getKey()).equals(name)).findFirst();
            problems.add(removed.isPresent()
                    ? "The environment variable " + name + " sets the option " + removed.get().getKey() + ", which was removed; " + removed.get().getValue()
                    : "Unknown environment variable " + name + "; did you mean " + closest(name, validEnv) + "?");
        }
        return problems;
    }

    static String closest(String name, Set<String> candidates) {
        String best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (String candidate : candidates) {
            int distance = distance(name, candidate);
            if (distance < bestDistance) {
                best = candidate;
                bestDistance = distance;
            }
        }
        return best;
    }

    static int distance(String a, String b) {
        int[] previous = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            int[] current = new int[b.length() + 1];
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int substitution = previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(substitution, Math.min(previous[j], current[j - 1]) + 1);
            }
            previous = current;
        }
        return previous[b.length()];
    }
}
