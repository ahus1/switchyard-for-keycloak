// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;

import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.Test;

/** The packages of the proxy and the imports allowed between them (R-DEV-23 … R-DEV-27). */
class ArchitectureTest {

    private static final String ROOT = "org.keycloak.switchyard.proxy";

    private static final String WHY =
            "the code map's rules allow it: see docs/development/code-map.md#the-proxys-packages, and ask the maintainer before you move code or change a rule to pass this test";

    private static final JavaClasses MAIN = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(ROOT);

    private static final JavaClasses TESTS = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.ONLY_INCLUDE_TESTS)
            .importPackages(ROOT);

    private static String pkg(String name) {
        return ROOT + "." + name + "..";
    }

    /** Each layer may import only itself and the layers above it; the order rules out a cycle. */
    @Test
    void thePackagesFormLayers() {
        layeredArchitecture()
                .consideringOnlyDependenciesInLayers()
                .ensureAllClassesAreContainedInArchitecture()
                .layer("Common").definedBy(pkg("common"))
                .layer("State").definedBy(pkg("state"))
                .layer("Queue").definedBy(pkg("queue"))
                .layer("Freeze").definedBy(pkg("freeze"))
                .layer("Routing").definedBy(pkg("routing"))
                .layer("Ingestion").definedBy(pkg("ingestion"))
                .layer("Root").definedBy(ROOT)
                .whereLayer("State").mayOnlyBeAccessedByLayers("Queue", "Freeze", "Routing", "Ingestion", "Root")
                .whereLayer("Queue").mayOnlyBeAccessedByLayers("Routing", "Ingestion", "Root")
                .whereLayer("Freeze").mayOnlyBeAccessedByLayers("Routing", "Ingestion", "Root")
                .whereLayer("Routing").mayOnlyBeAccessedByLayers("Ingestion", "Root")
                .whereLayer("Ingestion").mayOnlyBeAccessedByLayers("Root")
                .whereLayer("Root").mayNotBeAccessedByAnyLayer()
                .because("each class belongs to the root package, common or one capability, and imports only the layers above it, as " + WHY)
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
