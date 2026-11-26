// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/** Every option of the extension is on the reference page, and the page names no other (R-CI-19). */
class ReferencePageTest {

    private static final Path PAGE = Path.of(System.getProperty("switchyard.reference-page", "../docs/reference.md"));

    @Test
    void extensionOptionsMatchTheReferencePage() throws IOException {
        Set<String> real = new TreeSet<>();
        SwitchyardConfig.OPTIONS.forEach(name -> real.add(SwitchyardConfig.OPTION_PREFIX + name));
        Set<String> documented = optionsOfSection(Files.readAllLines(PAGE), "## Options of the extension");

        List<String> problems = new ArrayList<>();
        real.stream().filter(name -> !documented.contains(name))
                .forEach(name -> problems.add("option " + name + " is missing from docs/reference.md"));
        documented.stream().filter(name -> !real.contains(name))
                .forEach(name -> problems.add("docs/reference.md names option " + name + " which the extension does not have"));
        assertTrue(problems.isEmpty(), String.join("; ", problems));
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
