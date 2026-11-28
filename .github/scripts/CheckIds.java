import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Fails when an ID such as {@code R-CI-15}, {@code D-147} or {@code L-24} is defined twice, and when the default
 * upgrade path in {@code .github/supported-versions.json} differs from the POM's (R-CI-15, D-145, D-147) or from the
 * defaults of {@code BLUE_VERSION} and {@code GREEN_VERSION} in {@code examples/compose/compose.yaml} (R-CMP-1, D-160) or the
 * pins of the Keycloak images and of the Operator in {@code examples/kubernetes/} (R-K8S-1, D-162), and when
 * {@code README.md}, {@code SECURITY.md} or a file in {@code docs/} names an ID outside an HTML comment (R-DOC-15).
 * The spikes ({@code docs/spike-*.md}) and the release notes are exempt, and {@code docs/threat-model.md} keeps its
 * {@code TM-*} IDs.
 * <p>
 * It checks the Markdown under {@code docs/slides/}, apart from {@code node_modules/} and the build output, for an ID
 * anywhere in the file, speaker notes included (R-SLD-4, D-243).
 * In the decks ({@code docs/slides/*.md} and {@code docs/slides/shared/*.md}, not the README) it fails on a
 * {@code style=} attribute and on a {@code class=} of an HTML element with a class that does not start with
 * {@code sy-}, a Vue component's included, and on an element other than {@code div}, {@code SwitchyardLogo}, {@code Screenshot} and the
 * {@code noto-} pictograms, outside code blocks and inline code (R-SLD-14, D-244, D-247).
 * It fails on an emoji or a pictogram ({@code <noto-…>}) in {@code docs/slides/decision-makers.md} (R-SLD-14, D-245, D-247).
 * <p>
 * The decision log repeats the plans' decisions, the registers repeat the limitations and follow-ups the specs
 * introduce, and the operations guide repeats the limitations, so an ID may be defined once in each group: the
 * decision log, the registers, the specs and plans, and the user docs.
 * A requirement may be defined once in each file, as a later spec restates the requirements it changes.
 * A list item that starts with the ID and a colon summarises a definition made elsewhere.
 * <p>
 * It fails when a {@code tasks.md} has every task box ticked but is neither accepted nor done and awaiting acceptance,
 * or is accepted with a box open (R-DEV-20, D-190), and when one that is neither a draft nor accepted has no handover
 * with a {@code Next:} line (R-DEV-10).
 * It fails when {@code AGENTS.md} exceeds 10 KB (R-DEV-21).
 * <p>
 * When the checks pass, it prints each feature with the status of its spec, plan and tasks (R-DEV-16), and the next
 * free number of each ID prefix, counted over every occurrence, so a retired or withdrawn ID is not handed out again
 * (R-DEV-9, D-191).
 * Run from the repository root: {@code java .github/scripts/CheckIds.java}.
 */
public class CheckIds {

    private static final String ID = "((?:C|R|D|DV|CA|A|L|KF|TM)-(?:[A-Z][A-Z0-9]*-)?\\d+)";

    private static final List<Pattern> DEFINITIONS = List.of(
            Pattern.compile("^\\s*- \\*\\*" + ID + "\\*\\*"),
            Pattern.compile("^- `((?:D|DV|CA)-\\d+)` "),
            Pattern.compile("^#+ `?" + ID + "\\b"),
            Pattern.compile("^\\| `" + ID + "` \\|"));

    private static final Path DECISION_LOG = Path.of(".spec", "decisions.md");

    private static final Path SPECS = Path.of(".spec", "specs");

    private static final long AGENTS_MAX_BYTES = 10 * 1024;

    private static final Path SUPPORTED_VERSIONS = Path.of("docs", "supported-versions.md");

    public static void main(String[] args) throws IOException {
        List<String> errors = new ArrayList<>();
        if (List.of(args).contains("--fix")) {
            Files.writeString(SUPPORTED_VERSIONS, supportedVersions(Files.readString(Path.of(".github", "supported-versions.json"))));
        }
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
        checkSupportedVersions(errors);
        checkUserDocs(errors);
        checkSlides(errors);
        checkTasks(errors);
        checkFrozen(errors);
        checkAgentsSize(errors);

        errors.forEach(System.err::println);
        if (!errors.isEmpty()) {
            System.exit(1);
        }
        printFeatures();
        printNextIds();
        System.out.println("Checked " + definitions.size() + " definitions, the default upgrade path, the supported versions page, the IDs in the user docs, the decks and the size of AGENTS.md.");
    }

    /** AGENTS.md is read in every session, so a rule that does not apply to every session goes to the developer guide (R-DEV-21). */
    private static void checkAgentsSize(List<String> errors) throws IOException {
        long size = Files.size(Path.of("AGENTS.md"));
        if (size > AGENTS_MAX_BYTES) {
            errors.add("AGENTS.md has " + size + " bytes, more than " + AGENTS_MAX_BYTES
                    + "; move what not every session needs to docs/development/ (R-DEV-21)");
        }
    }

    private static void checkTasks(List<String> errors) throws IOException {
        Pattern box = Pattern.compile("^- \\[([ x])\\] \\*\\*T-\\d+");
        try (Stream<Path> dirs = Files.list(SPECS)) {
            for (Path tasks : dirs.map(dir -> dir.resolve("tasks.md")).filter(Files::exists).sorted().toList()) {
                List<String> lines = Files.readAllLines(tasks);
                String status = status(tasks);
                long open = lines.stream().map(box::matcher).filter(m -> m.find() && m.group(1).equals(" ")).count();
                long done = lines.stream().map(box::matcher).filter(m -> m.find() && m.group(1).equals("x")).count();
                boolean accepted = status.startsWith("accepted");
                boolean awaiting = status.startsWith("done, awaiting acceptance");
                if (open == 0 && done > 0 && !accepted && !awaiting) {
                    errors.add(tasks + ": every task is done but the status is '" + status
                            + "'; set it to 'done, awaiting acceptance' or 'accepted' (R-DEV-20)");
                }
                if (accepted && open > 0) {
                    errors.add(tasks + ": accepted with " + open + " open task(s) (R-DEV-20)");
                }
                boolean handover = false;
                boolean inHandover = false;
                for (String line : lines) {
                    if (line.startsWith("## ")) {
                        inHandover = line.equals("## Handover");
                    } else if (inHandover && line.startsWith("Next:")) {
                        handover = true;
                    }
                }
                if (!accepted && !status.contains("draft") && !handover) {
                    errors.add(tasks + ": in implementation without a '## Handover' section with a 'Next:' line (R-DEV-10)");
                }
            }
        }
    }

    /** A frozen spec names the capability file that took over its requirements, and that file defines each requirement and assumption of the spec; limitations and decisions have registers of their own (D-278). */
    private static void checkFrozen(List<String> errors) throws IOException {
        Pattern capability = Pattern.compile("\\(\\.\\./\\.\\./capabilities/([\\w-]+\\.md)\\)");
        try (Stream<Path> dirs = Files.list(SPECS)) {
            for (Path spec : dirs.map(dir -> dir.resolve("spec.md")).filter(Files::exists).sorted().toList()) {
                if (!status(spec).contains("frozen")) {
                    continue;
                }
                Matcher link = capability.matcher(Files.readString(spec));
                List<Path> files = new ArrayList<>();
                while (link.find()) {
                    files.add(Path.of(".spec", "capabilities", link.group(1)));
                }
                if (files.isEmpty()) {
                    errors.add(spec + ": frozen, but it links no capability file, such as ../../capabilities/slides.md (D-278)");
                    continue;
                }
                List<String> defined = new ArrayList<>();
                boolean missing = false;
                for (Path file : files) {
                    if (!Files.exists(file)) {
                        errors.add(spec + ": frozen, but " + file + " does not exist (D-278)");
                        missing = true;
                        continue;
                    }
                    for (String line : Files.readAllLines(file)) {
                        String id = definedId(file, line);
                        if (id != null) {
                            defined.add(id);
                        }
                    }
                }
                if (missing) {
                    continue;
                }
                for (String line : Files.readAllLines(spec)) {
                    String id = definedId(spec, line);
                    if (id != null && (id.startsWith("R-") || id.startsWith("A-")) && !defined.contains(id)) {
                        errors.add(spec + ": " + id + " is not defined in " + files + " (D-278)");
                    }
                }
            }
        }
    }

    private static void printFeatures() throws IOException {
        System.out.println("Features (spec | plan | tasks):");
        try (Stream<Path> dirs = Files.list(SPECS)) {
            for (Path dir : dirs.filter(Files::isDirectory).sorted().toList()) {
                List<String> states = new ArrayList<>();
                for (String name : List.of("spec.md", "plan.md", "tasks.md")) {
                    states.add(status(dir.resolve(name)));
                }
                System.out.println("  " + dir.getFileName() + ": " + String.join(" | ", states));
            }
        }
    }

    private static String status(Path file) throws IOException {
        if (!Files.exists(file)) {
            return "-";
        }
        for (String line : Files.readAllLines(file)) {
            if (line.startsWith("Status:")) {
                return line.substring("Status:".length()).trim().replaceAll("\\.$", "");
            }
        }
        return "no status";
    }

    private static void printNextIds() throws IOException {
        Pattern id = Pattern.compile("(?<![\\w-])((?:C|R|D|DV|CA|A|L|KF|TM|T)-(?:[A-Z]+-)?)(\\d+)(?![\\w-])");
        Map<String, Integer> highest = new TreeMap<>();
        List<Path> files = markdown(Path.of(".spec"), Path.of("docs"));
        files.add(Path.of("AGENTS.md"));
        for (Path file : files) {
            Matcher matcher = id.matcher(Files.readString(file));
            while (matcher.find()) {
                highest.merge(matcher.group(1), Integer.parseInt(matcher.group(2)), Math::max);
            }
        }
        StringBuilder next = new StringBuilder("Next free IDs:");
        highest.forEach((prefix, number) -> next.append(' ').append(prefix).append(number + 1));
        System.out.println(next);
    }

    private static void checkUserDocs(List<String> errors) throws IOException {
        Pattern id = Pattern.compile("(?<![\\w-])" + ID + "(?![\\w-])");
        Path threatModel = Path.of("docs", "threat-model.md");
        List<Path> files = new ArrayList<>(List.of(Path.of("README.md"), Path.of("SECURITY.md")));
        try (Stream<Path> docs = Files.list(Path.of("docs"))) {
            docs.filter(p -> p.toString().endsWith(".md") && !p.getFileName().toString().startsWith("spike-"))
                    .sorted().forEach(files::add);
        }
        for (Path file : files) {
            if (!Files.exists(file)) {
                continue;
            }
            List<String> lines = Files.readAllLines(file);
            boolean inComment = false;
            for (int i = 0; i < lines.size(); i++) {
                StringBuilder text = new StringBuilder();
                String rest = lines.get(i);
                while (!rest.isEmpty()) {
                    if (inComment) {
                        int end = rest.indexOf("-->");
                        inComment = end < 0;
                        rest = end < 0 ? "" : rest.substring(end + 3);
                    } else {
                        int start = rest.indexOf("<!--");
                        text.append(start < 0 ? rest : rest.substring(0, start));
                        inComment = start >= 0;
                        rest = start < 0 ? "" : rest.substring(start + 4);
                    }
                }
                Matcher matcher = id.matcher(text);
                while (matcher.find()) {
                    if (file.equals(threatModel) && matcher.group(1).startsWith("TM-")) {
                        continue;
                    }
                    errors.add(file + ":" + (i + 1) + ": " + matcher.group(1)
                            + " in the rendered text of a user doc; name it in words or put it in an HTML comment (R-DOC-15)");
                }
            }
        }
    }

    private static final Path SLIDES = Path.of("docs", "slides");

    private static boolean generated(Path file) {
        return file.startsWith(SLIDES) && (file.startsWith(SLIDES.resolve("dist")) || file.startsWith(SLIDES.resolve(".slidev"))
                || StreamSupport.stream(file.spliterator(), false).anyMatch(part -> part.toString().equals("node_modules")));
    }

    /** Slidev's speaker notes are HTML comments, so unlike a user doc a deck is checked as a whole (D-243). */
    private static void checkSlides(List<String> errors) throws IOException {
        if (!Files.isDirectory(SLIDES)) {
            return;
        }
        Pattern id = Pattern.compile("(?<![\\w-])" + ID + "(?![\\w-])");
        Pattern tag = Pattern.compile("<([A-Za-z][\\w.-]*)\\b[^<>]*>");
        Pattern style = Pattern.compile("\\bstyle\\s*=");
        Pattern classes = Pattern.compile("\\bclass\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");
        Pattern pictogram = Pattern.compile("<noto-");
        Pattern allowed = Pattern.compile("div|SwitchyardLogo|Screenshot|SwitchCycle|ProxyQueue|ProxySpill|HowItWorks|noto-[a-z0-9-]+");
        Path decisionMakers = SLIDES.resolve("decision-makers.md");
        for (Path file : markdown(SLIDES)) {
            List<String> lines = Files.readAllLines(file);
            boolean deck = !file.getFileName().toString().equals("README.md") && !file.getFileName().toString().equals("LICENSE.md");
            boolean fenced = false;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                String where = file + ":" + (i + 1) + ": ";
                // The README is a user doc: an ID may stay in an HTML comment (R-DOC-15)
                Matcher matcher = id.matcher(deck ? line : line.replaceAll("<!--.*?-->", ""));
                while (matcher.find()) {
                    errors.add(where + matcher.group(1) + " in a slide or its speaker notes; name it in words (R-SLD-4, D-243)");
                }
                if (line.stripLeading().startsWith("```")) {
                    fenced = !fenced;
                }
                if (deck && !fenced) {
                    Matcher element = tag.matcher(line.replaceAll("`[^`]*`", ""));
                    while (element.find()) {
                        String attributes = element.group();
                        if (!allowed.matcher(element.group(1)).matches()) {
                            errors.add(where + "the element " + element.group(1) + "; a deck uses div, SwitchyardLogo, Screenshot, SwitchCycle, ProxyQueue, ProxySpill, HowItWorks and <noto-…> pictograms only (R-SLD-14, D-244, D-247, D-249, D-250, D-251)");
                        }
                        if (style.matcher(attributes).find()) {
                            errors.add(where + "a style attribute in " + element.group(1) + "; use a sy- class of the theme (R-SLD-14, D-244)");
                        }
                        Matcher cls = classes.matcher(attributes);
                        while (cls.find()) {
                            String value = cls.group(1) != null ? cls.group(1) : cls.group(2);
                            for (String name : value.trim().split("\\s+")) {
                                if (!name.startsWith("sy-")) {
                                    errors.add(where + "the class '" + name + "' on " + element.group(1) + " does not start with sy-; use a class of the theme (R-SLD-14, D-244)");
                                }
                            }
                        }
                    }
                }
                if (file.equals(decisionMakers)) {
                    line.codePoints().filter(CheckIds::emoji).findFirst().ifPresent(cp -> errors.add(where + "the emoji "
                            + new String(Character.toChars(cp)) + " (U+" + Integer.toHexString(cp).toUpperCase()
                            + ") in the decision makers' deck, which has none (R-SLD-14, D-245)"));
                    if (pictogram.matcher(line).find()) {
                        errors.add(where + "a pictogram in the decision makers' deck, which has none (R-SLD-14, D-245, D-247)");
                    }
                }
            }
        }
    }

    private static boolean emoji(int cp) {
        return Character.isEmojiPresentation(cp) || cp == 0xFE0F || cp == 0x20E3 || cp >= 0x2300 && Character.isExtendedPictographic(cp);
    }

    private static List<Path> markdown(Path... roots) throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path root : roots) {
            try (Stream<Path> walk = Files.walk(root)) {
                walk.filter(p -> p.toString().endsWith(".md") && !generated(p)).sorted().forEach(files::add);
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

    /** The page is rendered from the JSON, so it cannot drift from what CI tests (D-255). */
    private static void checkSupportedVersions(List<String> errors) throws IOException {
        String expected = supportedVersions(Files.readString(Path.of(".github", "supported-versions.json")));
        if (!Files.exists(SUPPORTED_VERSIONS) || !Files.readString(SUPPORTED_VERSIONS).equals(expected)) {
            errors.add(SUPPORTED_VERSIONS + " differs from .github/supported-versions.json; run java .github/scripts/CheckIds.java --fix");
        }
    }

    /** The JSON's shape is fixed, so a pattern reads it without a JSON library; the default path comes first. */
    static String supportedVersions(String json) {
        Matcher array = Pattern.compile("\"supported\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(json);
        if (!array.find()) {
            throw new IllegalStateException(".github/supported-versions.json has no supported versions");
        }
        List<String> minors = Pattern.compile("\"([^\"]+)\"").matcher(array.group(1)).results().map(m -> m.group(1)).toList();
        String supported = minors.size() == 1 ? minors.getFirst()
                : String.join(", ", minors.subList(0, minors.size() - 1)) + " and " + minors.getLast();
        List<String> paths = Pattern.compile("\"blue\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"green\"\\s*:\\s*\"([^\"]+)\"").matcher(json).results()
                .map(m -> m.group(1) + " to " + m.group(2)).toList();
        StringBuilder text = new StringBuilder("# Supported Keycloak versions\n\n")
                .append("This release of Switchyard supports upgrades between Keycloak ").append(supported)
                .append(", with the rollback to the version you started from.\n")
                .append("A patch release of these minor releases works too.\n\n")
                .append("CI tests these upgrade paths, from the version `BLUE` runs to the version `GREEN` runs:\n\n");
        for (int i = 0; i < paths.size(); i++) {
            text.append("- ").append(paths.get(i)).append(i == 0 ? ", the default path of the tests" : "")
                    .append(i == paths.size() - 1 ? ".\n" : ";\n");
        }
        return text.append("\n<!-- Rendered from .github/supported-versions.json by `java .github/scripts/CheckIds.java --fix`; edit the JSON, not this page. -->\n").toString();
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
        String compose = Files.readString(Path.of("examples", "compose", "compose.yaml"));
        compareCompose(errors, "blue", defaults.group(1), compose, "BLUE_VERSION");
        compareCompose(errors, "green", defaults.group(2), compose, "GREEN_VERSION");
        compareKubernetes(errors, "blue", defaults.group(1), "keycloak-blue.yaml", "(?m)^  image: \\S+:([^:\\s]+)$");
        compareKubernetes(errors, "green", defaults.group(2), "keycloak-green.yaml", "(?m)^  image: \\S+:([^:\\s]+)$");
        compareKubernetes(errors, "green", defaults.group(2), "operator/kustomization.yaml", "keycloak-k8s-resources/([^/]+)/");
    }

    private static void compareKubernetes(List<String> errors, String cluster, String supported, String file, String pattern) throws IOException {
        String text = Files.readString(Path.of("examples", "kubernetes", file));
        Matcher matcher = Pattern.compile(pattern).matcher(text);
        if (!matcher.find()) {
            errors.add("examples/kubernetes/" + file + " has no version to compare with the " + cluster + " version");
        }
        while (matcher.hasMatch()) {
            if (!supported.equals(matcher.group(1))) {
                errors.add("The default " + cluster + " version is " + supported + " in .github/supported-versions.json but " + matcher.group(1) + " in examples/kubernetes/" + file);
            }
            matcher.find();
        }
    }

    private static void compareCompose(List<String> errors, String cluster, String supported, String compose, String variable) {
        Matcher matcher = Pattern.compile("\\$\\{" + variable + ":-([^}]+)\\}").matcher(compose);
        if (!matcher.find()) {
            errors.add("examples/compose/compose.yaml has no default for " + variable + ", as ${" + variable + ":-<version>}");
        } else if (!supported.equals(matcher.group(1))) {
            errors.add("The default " + cluster + " version is " + supported + " in .github/supported-versions.json but " + matcher.group(1) + " in examples/compose/compose.yaml");
        }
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
