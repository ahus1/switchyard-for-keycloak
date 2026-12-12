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

    private static final String REPOSITORY = "https://github.com/ahus1/switchyard-for-keycloak/blob/v%s/%s";
    // docs that need a checkout or are not for the people who run a release
    private static final Set<String> EXCLUDED_DOCS = Set.of("prfaq.md", "sandbox.md", "spike-multi-node-race.md");
    // the logo and its page, which are for people who use the logo, the developer guide, which needs a checkout, and the slide decks, which build from a checkout
    private static final Set<String> EXCLUDED_DOCS_FOLDERS = Set.of("logo", "development", "slides");
    // helper scripts that need a checkout
    private static final String CHECKOUT_ONLY_START = "<!-- checkout-only:start -->";
    private static final String CHECKOUT_ONLY_END = "<!-- checkout-only:end -->";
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
                if (!EXCLUDED_DOCS.contains(rel.toString()) && !EXCLUDED_DOCS_FOLDERS.contains(rel.getName(0).toString())) {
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
        copy(repo.resolve("LICENSE.txt"), out.resolve("LICENSE.txt"));
        // the root NOTICE plus the NOTICE files of the dependencies that the proxy bundles
        copy(repo.resolve("switchyard-proxy/target/generated-notice/META-INF/switchyard/NOTICE"), out.resolve("NOTICE"));
        write(out.resolve("README.md"), filter(read(assembly.resolve("README.md")), version));
        Path compose = out.resolve("examples/compose/compose.yaml");
        write(compose, publishedProxyImage(read(compose), version));
        write(out.resolve("examples/compose/.env"), filter(read(assembly.resolve("dist.env")), version));
        // the checkout's tag is the POM's version, which is the release's version in the ZIP
        Path kustomization = repo.resolve("examples/kubernetes/kustomization.yaml");
        write(out.resolve("examples/kubernetes/kustomization.yaml"), read(kustomization).replace("newTag: 999.0.0-SNAPSHOT", "newTag: " + version));

        try (Stream<Path> files = Files.walk(out)) {
            for (Path p : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".md"))::iterator) {
                write(p, rewriteLinks(stripCheckoutOnly(read(p), p), out, repo, p, version));
            }
        }
    }

    // The ZIP's example pulls the image of the release, which both roles share, instead of building it, in the one file that every Compose
    // implementation reads: podman-compose reads neither COMPOSE_FILE from .env nor the tag !reset of a second file.
    private static String publishedProxyImage(String compose, String version) {
        String build = """
                  build:
                    context: ../../switchyard-proxy/target/image
                  image: switchyard-example/proxy:dev
                """;
        if (!compose.contains(build)) {
            throw new IllegalStateException("The Switchyard image's build in examples/compose/compose.yaml has changed; update StageDist.publishedProxyImage");
        }
        return compose.replace(build, """
                  image: quay.io/ahus1/switchyard:%s
                  pull_policy: missing
                """.formatted(version));
    }

    private static String filter(String text, String version) {
        return text.replace("${project.version}", version);
    }

    // What only a checkout can do, such as a build with the Maven wrapper, sits between two marker lines in the example's
    // READMEs, and the ZIP, which has no wrapper and no sources, leaves it out.
    private static String stripCheckoutOnly(String markdown, Path file) {
        StringBuilder result = new StringBuilder();
        boolean skipping = false;
        for (String line : markdown.split("\n", -1)) {
            String trimmed = line.strip();
            if (trimmed.equals(CHECKOUT_ONLY_START)) {
                if (skipping) {
                    throw new IllegalStateException(file + " starts a checkout-only part inside another");
                }
                skipping = true;
            } else if (trimmed.equals(CHECKOUT_ONLY_END)) {
                if (!skipping) {
                    throw new IllegalStateException(file + " ends a checkout-only part that it did not start");
                }
                skipping = false;
            } else if (!skipping) {
                result.append(line).append('\n');
            }
        }
        if (skipping) {
            throw new IllegalStateException(file + " does not end its checkout-only part");
        }
        result.setLength(result.length() - 1);
        return result.toString().replaceAll("\n{3,}", "\n\n");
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
