// SPDX-License-Identifier: Apache-2.0
// Stages the content of the distribution ZIP (D-167): the docs, the example, the helper scripts and the README of
// the repository, with the links to files that the ZIP does not hold rewritten to the release's tag.
// Usage: java StageDist.java REPO_ROOT ASSEMBLY_DIR OUT_DIR VERSION
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class StageDist {

    private static final String REPOSITORY = "https://github.com/ahus1/switchyard/blob/v%s/%s";
    // docs that need a checkout or are not for the people who run a release
    private static final Set<String> EXCLUDED_DOCS = Set.of("prfaq.md", "sandbox.md", "spike-multi-node-race.md");
    // helper scripts that need a checkout
    private static final Set<String> EXCLUDED_SCRIPTS = Set.of("sandbox.sh");
    private static final Pattern LINK = Pattern.compile("(\\]\\()([^)\\s]+)((?:\\s+\"[^\"]*\")?\\))");
    private static final Pattern SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:.*");

    public static void main(String[] args) throws IOException {
        Path repo = Path.of(args[0]).toAbsolutePath().normalize();
        Path assembly = Path.of(args[1]).toAbsolutePath().normalize();
        Path out = Path.of(args[2]).toAbsolutePath().normalize();
        String version = args[3];

        if (Files.exists(out)) {
            try (Stream<Path> walk = Files.walk(out)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        Files.createDirectories(out);

        try (Stream<Path> docs = Files.walk(repo.resolve("docs"))) {
            for (Path p : (Iterable<Path>) docs.filter(f -> f.toString().endsWith(".md"))::iterator) {
                Path rel = repo.resolve("docs").relativize(p);
                if (!EXCLUDED_DOCS.contains(rel.toString())) {
                    copy(p, out.resolve("docs").resolve(rel));
                }
            }
        }
        try (Stream<Path> examples = Files.walk(repo.resolve("examples"))) {
            for (Path p : (Iterable<Path>) examples.filter(Files::isRegularFile)::iterator) {
                Path rel = repo.relativize(p);
                boolean generated = rel.toString().contains(".generated/") && !p.getFileName().toString().equals(".gitkeep");
                if (!generated && !rel.toString().contains("/target/")) {
                    copy(p, out.resolve(rel));
                }
            }
        }
        try (Stream<Path> scripts = Files.list(repo.resolve("dev"))) {
            for (Path p : (Iterable<Path>) scripts.filter(f -> f.toString().endsWith(".sh"))::iterator) {
                if (!EXCLUDED_SCRIPTS.contains(p.getFileName().toString())) {
                    copy(p, out.resolve("examples/compose/bin").resolve(p.getFileName()));
                }
            }
        }
        copy(repo.resolve("LICENSE.txt"), out.resolve("LICENSE.txt"));
        write(out.resolve("README.md"), filter(read(assembly.resolve("README.md")), version));
        write(out.resolve("examples/compose/compose.dist.yaml"), filter(read(assembly.resolve("compose.dist.yaml")), version));
        write(out.resolve("examples/compose/.env"), filter(read(assembly.resolve("dist.env")), version));
        // the checkout's tag is the POM's version, which is the release's version in the ZIP
        Path kustomization = repo.resolve("examples/kubernetes/kustomization.yaml");
        write(out.resolve("examples/kubernetes/kustomization.yaml"), read(kustomization).replace("newTag: 999.0.0-SNAPSHOT", "newTag: " + version));

        try (Stream<Path> files = Files.walk(out)) {
            for (Path p : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".md"))::iterator) {
                write(p, rewriteLinks(read(p), out, repo, p, version));
            }
        }
    }

    private static String filter(String text, String version) {
        return text.replace("${project.version}", version);
    }

    private static String rewriteLinks(String markdown, Path zip, Path repo, Path file, String version) {
        StringBuilder result = new StringBuilder();
        boolean fenced = false;
        for (String line : markdown.split("\n", -1)) {
            if (line.stripLeading().startsWith("```")) {
                fenced = !fenced;
            }
            result.append(fenced ? line : rewriteLine(line, zip, repo, file, version)).append('\n');
        }
        result.setLength(result.length() - 1);
        return result.toString();
    }

    private static String rewriteLine(String line, Path zip, Path repo, Path file, String version) {
        Matcher m = LINK.matcher(line);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + rewrite(m.group(2), zip, repo, file, version) + m.group(3)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String rewrite(String target, Path zip, Path repo, Path file, String version) {
        if (target.startsWith("#") || target.startsWith("/") || SCHEME.matcher(target).matches()) {
            return target;
        }
        int hash = target.indexOf('#');
        String path = hash < 0 ? target : target.substring(0, hash);
        String fragment = hash < 0 ? "" : target.substring(hash);
        Path resolved = file.getParent().resolve(path).normalize();
        if (!resolved.startsWith(zip)) {
            throw new IllegalStateException("The link " + target + " in " + zip.relativize(file) + " leaves the repository");
        }
        String zipPath = zip.relativize(resolved).toString();
        if (Files.exists(resolved)) {
            return target;
        }
        // the helper scripts live in dev/ in the repository and in examples/compose/bin/ in the ZIP
        if (zipPath.equals("dev") || zipPath.startsWith("dev/")) {
            Path moved = zip.resolve("examples/compose/bin").resolve(zipPath.equals("dev") ? "" : zipPath.substring(4)).normalize();
            if (Files.exists(moved)) {
                String relative = file.getParent().relativize(moved).toString();
                return (relative.isEmpty() ? "." : relative) + (Files.isDirectory(moved) ? "/" : "") + fragment;
            }
        }
        if (!Files.exists(repo.resolve(zipPath))) {
            throw new IllegalStateException("The link " + target + " in " + zip.relativize(file) + " points to a file that does not exist: " + zipPath);
        }
        return String.format(REPOSITORY, version, zipPath) + fragment;
    }

    private static String read(Path p) throws IOException {
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    private static void write(Path p, String text) throws IOException {
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    private static void copy(Path from, Path to) throws IOException {
        Files.createDirectories(to.getParent());
        Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
    }
}
