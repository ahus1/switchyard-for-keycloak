import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Fails when an ID such as {@code R-CI-15}, {@code D-147} or {@code L-24} is defined twice, and when the default
 * upgrade path in {@code .github/supported-versions.json} differs from the POM's (R-CI-15, D-145, D-147).
 * <p>
 * The decision log repeats the plans' decisions, the registers repeat the limitations and follow-ups the specs
 * introduce, and the operations guide repeats the limitations, so an ID may be defined once in each group: the
 * decision log, the registers, the specs and plans, and the user docs.
 * A requirement may be defined once in each file, as a later spec restates the requirements it changes.
 * A list item that starts with the ID and a colon summarises a definition made elsewhere.
 * Run from the repository root: {@code java .github/scripts/CheckIds.java}.
 */
public class CheckIds {

    private static final String ID = "((?:C|R|D|DV|CA|A|L|KF|TM)-(?:[A-Z]+-)?\\d+)";

    private static final List<Pattern> DEFINITIONS = List.of(
            Pattern.compile("^\\s*- \\*\\*" + ID + "\\*\\*"),
            Pattern.compile("^- `((?:D|DV|CA)-\\d+)` "),
            Pattern.compile("^#+ `?" + ID + "\\b"),
            Pattern.compile("^\\| `" + ID + "` \\|"));

    private static final Path DECISION_LOG = Path.of(".spec", "decisions.md");

    private static final Path SPECS = Path.of(".spec", "specs");

    public static void main(String[] args) throws IOException {
        List<String> errors = new ArrayList<>();
        Map<String, List<String>> definitions = new LinkedHashMap<>();
        for (Path file : markdown(Path.of(".spec"), Path.of("docs"))) {
            List<String> lines = Files.readAllLines(file);
            for (int i = 0; i < lines.size(); i++) {
                String id = definedId(file, lines.get(i));
                if (id != null) {
                    String scope = id.startsWith("R-") ? file.toString() : group(file);
                    definitions.computeIfAbsent(scope + " " + id, k -> new ArrayList<>()).add(file + ":" + (i + 1));
                }
            }
        }
        definitions.forEach((key, places) -> {
            if (places.size() > 1) {
                errors.add(key.substring(key.lastIndexOf(' ') + 1) + " is defined more than once: " + String.join(", ", places));
            }
        });
        checkDefaultPath(errors);

        errors.forEach(System.err::println);
        if (!errors.isEmpty()) {
            System.exit(1);
        }
        System.out.println("Checked " + definitions.size() + " definitions and the default upgrade path.");
    }

    private static List<Path> markdown(Path... roots) throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path root : roots) {
            try (Stream<Path> walk = Files.walk(root)) {
                walk.filter(p -> p.toString().endsWith(".md")).sorted().forEach(files::add);
            }
        }
        return files;
    }

    private static String definedId(Path file, String line) {
        for (Pattern pattern : DEFINITIONS) {
            boolean table = pattern.pattern().startsWith("^\\|");
            if (table != file.equals(DECISION_LOG)) {
                continue;
            }
            Matcher matcher = pattern.matcher(line);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        return null;
    }

    private static String group(Path file) {
        if (file.equals(DECISION_LOG)) {
            return "log";
        }
        if (file.startsWith(SPECS)) {
            return "specs";
        }
        return file.startsWith("docs") ? "docs" : "registers";
    }

    private static void checkDefaultPath(List<String> errors) throws IOException {
        String versions = Files.readString(Path.of(".github", "supported-versions.json"));
        Matcher defaults = Pattern.compile("\"default\"\\s*:\\s*\\{\\s*\"blue\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"green\"\\s*:\\s*\"([^\"]+)\"").matcher(versions);
        if (!defaults.find()) {
            errors.add(".github/supported-versions.json has no default path with blue and green");
            return;
        }
        String pom = Files.readString(Path.of("pom.xml"));
        compare(errors, "blue", defaults.group(1), property(pom, "keycloak.baseline.version"));
        compare(errors, "green", defaults.group(2), property(pom, "keycloak.latest.version"));
    }

    private static String property(String pom, String name) {
        Matcher matcher = Pattern.compile("<" + Pattern.quote(name) + ">([^<]+)</").matcher(pom);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static void compare(List<String> errors, String cluster, String supported, String pom) {
        if (!supported.equals(pom)) {
            errors.add("The default " + cluster + " version is " + supported + " in .github/supported-versions.json but " + pom + " in pom.xml");
        }
    }
}
