// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import io.smallrye.config.ConfigMapping.NamingStrategy;
import io.smallrye.config.ConfigMappingInterface;
import io.smallrye.config.ConfigMappingInterface.Property;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;

/**
 * Every {@code switchyard.*} option of the proxy, apart from deprecated ones, is on the reference page, and the page names no other (R-CI-19);
 * the same holds for every status code (R-STA-15, D-175).
 */
class ReferencePageTest {

    private static final Path PAGE = Path.of(System.getProperty("switchyard.reference-page", "../docs/reference.md"));

    @Test
    void proxyOptionsMatchTheReferencePage() throws IOException {
        Set<String> real = new TreeSet<>();
        collect("switchyard", ConfigMappingInterface.getConfigurationInterface(SwitchyardConfig.class), real);
        Set<String> documented = optionsOfSection(Files.readAllLines(PAGE), "## Options of the proxy").stream()
                .filter(name -> name.startsWith("switchyard."))
                .collect(java.util.stream.Collectors.toCollection(TreeSet::new));

        List<String> problems = new ArrayList<>();
        real.stream().filter(name -> !documented.contains(name))
                .forEach(name -> problems.add("option " + name + " is missing from docs/reference.md"));
        documented.stream().filter(name -> !real.contains(name))
                .forEach(name -> problems.add("docs/reference.md names option " + name + " which the proxy does not have"));
        assertTrue(problems.isEmpty(), String.join("; ", problems));
    }

    @Test
    void statusCodesMatchTheReferencePage() throws IOException {
        List<String> lines = Files.readAllLines(PAGE);
        Set<String> documented = new TreeSet<>();
        documented.addAll(firstColumnCodes(lines, "## Refusals"));
        documented.addAll(firstColumnCodes(lines, "## Codes"));
        Set<String> real = Arrays.stream(StatusCode.values()).map(StatusCode::name).collect(Collectors.toCollection(TreeSet::new));

        List<String> problems = new ArrayList<>();
        real.stream().filter(code -> !documented.contains(code))
                .forEach(code -> problems.add("code " + code + " is missing from docs/reference.md"));
        documented.stream().filter(code -> !real.contains(code))
                .forEach(code -> problems.add("docs/reference.md names code " + code + " which the proxy does not have"));
        assertTrue(problems.isEmpty(), String.join("; ", problems));
    }

    /** The codes in the first column of the tables of a section: upper-case names in backticks, so a mode in another column is no code. */
    private static Set<String> firstColumnCodes(List<String> lines, String heading) {
        Set<String> codes = new TreeSet<>();
        boolean inSection = false;
        for (String line : lines) {
            if (line.startsWith("## ")) {
                inSection = line.equals(heading);
            } else if (inSection && line.startsWith("| ")) {
                String firstColumn = line.substring(1, line.indexOf(" |", 2)).trim();
                if (firstColumn.matches("`[A-Z][A-Z0-9_]+`")) {
                    codes.add(firstColumn.substring(1, firstColumn.length() - 1));
                }
            }
        }
        return codes;
    }

    private static void collect(String prefix, ConfigMappingInterface type, Set<String> names) {
        for (Property property : type.getProperties()) {
            if (property.isDefaultMethod() || property.getMethod().isAnnotationPresent(Deprecated.class)) {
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

    private static Set<String> optionsOfSection(List<String> lines, String heading) {
        Set<String> names = new TreeSet<>();
        boolean inSection = false;
        for (String line : lines) {
            if (line.startsWith("## ")) {
                inSection = line.equals(heading);
            } else if (inSection && line.startsWith("| `")) {
                Matcher match = Pattern.compile("`([^`]+)`").matcher(line.substring(1, line.indexOf(" | ")));
                while (match.find()) {
                    names.add(match.group(1));
                }
            }
        }
        return names;
    }
}
