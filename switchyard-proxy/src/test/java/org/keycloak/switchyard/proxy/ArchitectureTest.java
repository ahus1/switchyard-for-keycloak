// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.CompositeArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.Test;

/** The packages of the proxy and the imports allowed between them (R-DEV-23 … R-DEV-27). */
class ArchitectureTest {

    private static final String ROOT = "org.keycloak.switchyard.proxy";

    private static final String WHY =
            "the code map's rules allow it: see docs/development/code-map.md#the-proxys-packages, and ask the maintainer before you move code or change a rule to pass this test";

    /** Each capability package with the capability packages it may import, besides {@code common}. */
    private static final Map<String, List<String>> ALLOWED = allowed();

    private static Map<String, List<String>> allowed() {
        var allowed = new LinkedHashMap<String, List<String>>();
        allowed.put("state", List.of());
        allowed.put("queue", List.of("state"));
        allowed.put("freeze", List.of("state"));
        allowed.put("routing", List.of("state", "queue", "freeze"));
        allowed.put("ingestion", List.of("state", "queue", "freeze", "routing"));
        return allowed;
    }

    private static final JavaClasses MAIN = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(ROOT);

    private static final JavaClasses TESTS = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.ONLY_INCLUDE_TESTS)
            .importPackages(ROOT);

    private static String pkg(String name) {
        return ROOT + "." + name + "..";
    }

    private static String[] packages(List<String> names) {
        return names.stream().map(ArchitectureTest::pkg).toArray(String[]::new);
    }

    @Test
    void everyClassSitsInOneOfThePackages() {
        var packages = new ArrayList<String>();
        packages.add(ROOT);
        packages.add(pkg("common"));
        ALLOWED.keySet().forEach(name -> packages.add(pkg(name)));
        classes()
                .should()
                .resideInAnyPackage(packages.toArray(String[]::new))
                .because("each class belongs to the root package, common or one capability, as " + WHY)
                .check(MAIN);
    }

    @Test
    void commonImportsNoOtherPackageOfTheProxy() {
        noClasses()
                .that()
                .resideInAPackage(pkg("common"))
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(rootAndCapabilities())
                .because("common holds what several capabilities use, so it imports none of them, as " + WHY)
                .check(MAIN);
    }

    private static String[] rootAndCapabilities() {
        var packages = new ArrayList<String>();
        packages.add(ROOT);
        ALLOWED.keySet().forEach(name -> packages.add(pkg(name)));
        return packages.toArray(String[]::new);
    }

    @Test
    void noCapabilityImportsTheRootPackage() {
        noClasses()
                .that()
                .resideInAnyPackage(packages(List.copyOf(ALLOWED.keySet())))
                .should()
                .dependOnClassesThat()
                .resideInAPackage(ROOT)
                .because("the root package wires the capabilities, so they reach it only through an interface in common, as "
                        + WHY)
                .check(MAIN);
    }

    @Test
    void eachCapabilityImportsOnlyItsAllowedCapabilities() {
        var rules = new ArrayList<ArchRule>();
        ALLOWED.forEach((name, allowed) -> {
            var forbidden = ALLOWED.keySet().stream()
                    .filter(other -> !other.equals(name) && !allowed.contains(other))
                    .toList();
            if (!forbidden.isEmpty()) {
                rules.add(noClasses()
                        .that()
                        .resideInAPackage(pkg(name))
                        .should()
                        .dependOnClassesThat()
                        .resideInAnyPackage(packages(forbidden))
                        .because(name + " may import only common and "
                                + (allowed.isEmpty() ? "no capability" : allowed) + ", as " + WHY));
            }
        });
        CompositeArchRule.of(rules).check(MAIN);
    }

    @Test
    void theCapabilityPackagesAreFreeOfCycles() {
        slices().matching(ROOT + ".(*)..")
                .should()
                .beFreeOfCycles()
                .because("a cycle ties two capabilities into one, and " + WHY)
                .check(MAIN);
    }

    @Test
    void eachTestSitsInThePackageOfItsClass() {
        Map<String, JavaClass> main = MAIN.stream()
                .filter(c -> !c.isNestedClass())
                .collect(Collectors.toMap(JavaClass::getSimpleName, Function.identity(), (a, b) -> a));
        classes()
                .that()
                .haveSimpleNameEndingWith("Test")
                .should(new ArchCondition<>("sit in the package of the class they are named after") {
                    @Override
                    public void check(JavaClass test, ConditionEvents events) {
                        String name = test.getSimpleName();
                        JavaClass subject = main.get(name.substring(0, name.length() - "Test".length()));
                        boolean ok = subject == null || subject.getPackageName().equals(test.getPackageName());
                        events.add(new SimpleConditionEvent(
                                test,
                                ok,
                                test.getName() + " tests "
                                        + (subject == null ? "no class of its name" : subject.getName())
                                        + " but sits in " + test.getPackageName()));
                    }
                })
                .because("the tests of a capability sit with its classes, as " + WHY)
                .check(TESTS);
    }
}
