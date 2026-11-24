import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;

import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Lists the write endpoints of a Keycloak release from its sources, for the built-in rules of the proxy (R-TST-3, D-201).
 * <p>
 * Usage: {@code java .github/scripts/ListWriteEndpoints.java <keycloak-repository> <tag> [--sources]}; it reads the tag
 * through {@code git cat-file}, so the repository needs no checkout, and {@code --sources} names the method behind each
 * line, for the review.
 * It parses the main sources without compiling them, starts at the classes with a {@code @Path} and at the realm and
 * admin realm resource providers, follows the sub-resource locators by their return type, by the resource classes that
 * a locator returning {@code Object} creates, or by the hints below for locators that look up a provider, and prints
 * each method other than {@code GET}, {@code HEAD} and {@code OPTIONS} with its path template, sorted.
 * A locator it cannot resolve is printed as a comment, so the review sees what the list may miss.
 */
public class ListWriteEndpoints {

    private static final Set<String> VERBS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS");
    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS");
    private static final List<String> EXCLUDED = List.of("integration/", "testsuite/", "test-framework/", "quarkus/", "docs/", "js/",
            "misc/", "operator/", "util/");

    /**
     * A locator that returns {@code Object} and looks up a provider: the types that implement {@code factory}, directly
     * or through a supertype, or every type when it is null, contribute the resource classes that their method
     * {@code create} creates, mounted with their provider ID in place of the locator's last path parameter when
     * {@code byId} holds.
     */
    record Hint(String factory, String create, boolean byId) {
    }

    private static final Map<String, Hint> HINTS = Map.of(
            "RealmsResource.getProtocol", new Hint("LoginProtocolFactory", "createProtocolEndpoint", true),
            "ClientRegistrationService.provider", new Hint("ClientRegistrationProviderFactory", "create", true),
            "OIDCLoginProtocolService.resolveExtension", new Hint("OIDCExtProviderFactory", "create", true),
            "IdentityBrokerService.getEndpoint", new Hint(null, "callback", false));

    /**
     * Locators whose last path parameter names a provider, mapped to the provider's factory: the walk lists their
     * resource once per provider that Keycloak ships, with the provider's ID in place of the parameter, so the rules can
     * tell the providers apart.
     */
    private static final Map<String, String> EXPANSIONS = Map.of("ScimRealmResource.resourceType", "ScimResourceTypeProviderFactory");

    /**
     * Locators that need no walk: the resource provider mounts, which the walk covers from the factories, and the admin
     * resource of a policy provider, which no policy provider that Keycloak ships implements.
     */
    private static final Set<String> COVERED = Set.of("RealmsResource.resolveRealmExtension", "RealmAdminResource.extension",
            "PolicyTypeService.getPolicyAdminResourceProvider");

    record Unit(String pkg, Map<String, String> imports, List<String> wildcards, Map<String, String> staticImports) {
    }

    record Method(String name, String verb, ExpressionTree path, boolean hasPath, String returnType, List<String> created,
                  List<String> returned, List<String> calls) {
    }

    static final class Type {
        final String fqn;
        final Unit unit;
        final String outer;
        ExpressionTree path;
        String superclass;
        final List<String> interfaces = new ArrayList<>();
        final List<Method> methods = new ArrayList<>();
        final List<String> created = new ArrayList<>();
        final Map<String, ExpressionTree> constants = new HashMap<>();
        ExpressionTree id;

        Type(String fqn, Unit unit, String outer) {
            this.fqn = fqn;
            this.unit = unit;
            this.outer = outer;
        }
    }

    private final Map<String, Type> types = new HashMap<>();
    private final Map<String, Set<String>> lines = new java.util.TreeMap<>();
    private final Set<String> unresolved = new TreeSet<>();
    private final Set<String> visited = new HashSet<>();
    private final Set<String> providers = new TreeSet<>();

    public static void main(String[] args) throws Exception {
        boolean sources = args.length == 3 && args[2].equals("--sources");
        if (args.length != 2 && !sources) {
            System.err.println("Usage: java ListWriteEndpoints.java <keycloak-repository> <tag> [--sources]");
            System.exit(2);
        }
        ListWriteEndpoints lister = new ListWriteEndpoints();
        lister.parse(read(args[0], args[1], files(args[0], args[1])));
        lister.walk();
        System.out.println("# Write endpoints of Keycloak " + args[1] + ", listed by .github/scripts/ListWriteEndpoints.java");
        lister.providers.forEach(p -> System.out.println("# provider: " + p));
        lister.unresolved.forEach(u -> System.out.println("# unresolved: " + u));
        lister.unreached().forEach(u -> System.out.println("# not reached: " + u));
        lister.lines.forEach((line, from) -> System.out.println(sources ? line + " # " + String.join(", ", from) : line));
    }

    private static List<String> files(String repo, String tag) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("git", "-C", repo, "ls-tree", "-r", "--name-only", tag).start();
        List<String> result = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            for (String path; (path = r.readLine()) != null; ) {
                if (path.endsWith(".java") && path.contains("/src/main/java/") && !path.contains("/tests/")
                        && EXCLUDED.stream().noneMatch(path::startsWith)) {
                    result.add(path);
                }
            }
        }
        if (p.waitFor() != 0) {
            throw new IOException("git ls-tree failed for " + tag);
        }
        return result;
    }

    private static List<JavaFileObject> read(String repo, String tag, List<String> paths) throws IOException {
        Process p = new ProcessBuilder("git", "-C", repo, "cat-file", "--batch").start();
        Thread writer = new Thread(() -> {
            try (OutputStream out = p.getOutputStream()) {
                for (String path : paths) {
                    out.write((tag + ":" + path + "\n").getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        writer.start();
        List<JavaFileObject> result = new ArrayList<>();
        try (InputStream in = p.getInputStream()) {
            for (String path : paths) {
                int size = Integer.parseInt(readLine(in).split(" ")[2]);
                String content = new String(in.readNBytes(size), StandardCharsets.UTF_8);
                in.read();
                result.add(new SimpleJavaFileObject(URI.create("string:///" + path), JavaFileObject.Kind.SOURCE) {
                    @Override
                    public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                        return content;
                    }
                });
            }
        }
        return result;
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0) {
                throw new IOException("unexpected end of the output of git cat-file");
            }
            b.append((char) c);
        }
        return b.toString();
    }

    private void parse(List<JavaFileObject> sources) throws IOException {
        JavacTask task = (JavacTask) ToolProvider.getSystemJavaCompiler().getTask(null, null, d -> {
        }, List.of("-proc:none"), null, sources);
        for (CompilationUnitTree cu : task.parse()) {
            String pkg = cu.getPackageName() == null ? "" : cu.getPackageName().toString();
            Map<String, String> imports = new HashMap<>();
            Map<String, String> staticImports = new HashMap<>();
            List<String> wildcards = new ArrayList<>();
            for (ImportTree i : cu.getImports()) {
                String name = i.getQualifiedIdentifier().toString();
                if (i.isStatic()) {
                    staticImports.put(simple(name), name);
                } else if (name.endsWith(".*")) {
                    wildcards.add(name.substring(0, name.length() - 2));
                } else {
                    imports.put(simple(name), name);
                }
            }
            Unit unit = new Unit(pkg, imports, wildcards, staticImports);
            for (Tree t : cu.getTypeDecls()) {
                if (t instanceof ClassTree c) {
                    addType(c, pkg.isEmpty() ? c.getSimpleName().toString() : pkg + "." + c.getSimpleName(), unit, null);
                }
            }
        }
    }

    private void addType(ClassTree c, String fqn, Unit unit, String outer) {
        Type type = new Type(fqn, unit, outer);
        types.put(fqn, type);
        type.path = pathOf(c.getModifiers().getAnnotations());
        if (c.getExtendsClause() != null) {
            if (c.getKind() == Tree.Kind.INTERFACE) {
                type.interfaces.add(rawName(c.getExtendsClause()));
            } else {
                type.superclass = rawName(c.getExtendsClause());
            }
        }
        for (Tree i : c.getImplementsClause()) {
            type.interfaces.add(rawName(i));
        }
        for (Tree member : c.getMembers()) {
            if (member instanceof ClassTree nested) {
                addType(nested, fqn + "." + nested.getSimpleName(), unit, fqn);
            } else if (member instanceof VariableTree v && v.getInitializer() != null) {
                type.constants.put(v.getName().toString(), v.getInitializer());
            } else if (member instanceof MethodTree m) {
                addMethod(type, m);
            }
        }
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitNewClass(NewClassTree node, Void unused) {
                type.created.add(rawName(node.getIdentifier()));
                return super.visitNewClass(node, unused);
            }

            @Override
            public Void visitClass(ClassTree node, Void unused) {
                return node == c || node.getSimpleName().isEmpty() ? super.visitClass(node, unused) : null;
            }
        }.scan(c, null);
    }

    private void addMethod(Type type, MethodTree m) {
        String verb = null;
        boolean hasPath = false;
        for (AnnotationTree a : m.getModifiers().getAnnotations()) {
            String name = simple(a.getAnnotationType().toString());
            if (VERBS.contains(name)) {
                verb = name;
            }
            hasPath |= name.equals("Path");
        }
        List<String> created = new ArrayList<>();
        List<String> returned = new ArrayList<>();
        List<String> calls = new ArrayList<>();
        ExpressionTree[] lastReturn = {null};
        if (m.getBody() != null) {
            new TreeScanner<Void, Void>() {
                @Override
                public Void visitNewClass(NewClassTree node, Void unused) {
                    created.add(rawName(node.getIdentifier()));
                    return super.visitNewClass(node, unused);
                }

                @Override
                public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
                    if (node.getMethodSelect() instanceof IdentifierTree id) {
                        calls.add(id.getName().toString());
                    } else if (node.getMethodSelect() instanceof MemberSelectTree s && s.getExpression().toString().equals("this")) {
                        calls.add(s.getIdentifier().toString());
                    }
                    return super.visitMethodInvocation(node, unused);
                }

                @Override
                public Void visitReturn(ReturnTree node, Void unused) {
                    if (node.getExpression() != null) {
                        lastReturn[0] = node.getExpression();
                        returned.add(node.getExpression().toString());
                    }
                    return super.visitReturn(node, unused);
                }

                @Override
                public Void visitClass(ClassTree node, Void unused) {
                    return null;
                }
            }.scan(m.getBody(), null);
        }
        if (m.getName().contentEquals("getId") && m.getParameters().isEmpty()) {
            type.id = lastReturn[0];
        }
        String returnType = m.getReturnType() == null ? null : rawName(m.getReturnType());
        type.methods.add(new Method(m.getName().toString(), verb, pathOf(m.getModifiers().getAnnotations()), hasPath, returnType, created,
                returned, calls));
    }

    private static String rawName(Tree t) {
        return t instanceof ParameterizedTypeTree p ? p.getType().toString() : t.toString();
    }

    private static String simple(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static ExpressionTree pathOf(List<? extends AnnotationTree> annotations) {
        for (AnnotationTree a : annotations) {
            if (simple(a.getAnnotationType().toString()).equals("Path") && !a.getArguments().isEmpty()) {
                ExpressionTree arg = a.getArguments().get(0);
                return arg instanceof AssignmentTree assignment ? assignment.getExpression() : arg;
            }
        }
        return null;
    }

    /** The value of a constant string expression in the context of a type, or null. */
    private String eval(ExpressionTree e, Type context, int depth) {
        if (e == null || context == null || depth > 10) {
            return null;
        }
        if (e instanceof LiteralTree l) {
            return l.getValue() instanceof String s ? s : null;
        }
        if (e instanceof ParenthesizedTree p) {
            return eval(p.getExpression(), context, depth + 1);
        }
        if (e instanceof BinaryTree b && b.getKind() == Tree.Kind.PLUS) {
            String l = eval(b.getLeftOperand(), context, depth + 1);
            String r = eval(b.getRightOperand(), context, depth + 1);
            return l == null || r == null ? null : l + r;
        }
        if (e instanceof IdentifierTree id) {
            String name = id.getName().toString();
            for (Type t = context; t != null; t = t.outer == null ? null : types.get(t.outer)) {
                String v = field(t, name, depth, new HashSet<>());
                if (v != null) {
                    return v;
                }
            }
            String imported = context.unit.staticImports().get(name);
            if (imported != null) {
                Type owner = types.get(imported.substring(0, imported.lastIndexOf('.')));
                return owner == null ? null : field(owner, name, depth, new HashSet<>());
            }
            return null;
        }
        if (e instanceof MemberSelectTree s) {
            Type owner = resolve(s.getExpression().toString(), context);
            return owner == null ? null : field(owner, s.getIdentifier().toString(), depth, new HashSet<>());
        }
        return null;
    }

    private String field(Type t, String name, int depth, Set<String> seen) {
        if (t == null || !seen.add(t.fqn)) {
            return null;
        }
        if (t.constants.containsKey(name)) {
            return eval(t.constants.get(name), t, depth + 1);
        }
        for (String s : supertypes(t)) {
            String v = field(resolve(s, t), name, depth, seen);
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    private static List<String> supertypes(Type t) {
        List<String> result = new ArrayList<>();
        if (t.superclass != null) {
            result.add(t.superclass);
        }
        result.addAll(t.interfaces);
        return result;
    }

    private String path(ExpressionTree e, Type context) {
        String value = eval(e, context, 0);
        if (value == null) {
            unresolved.add("path " + e + " in " + context.fqn);
            return "{" + e + "}";
        }
        String result = value.replaceAll("\\{\\s*([A-Za-z0-9_-]+)\\s*:[^}]*(\\{[^}]*}[^}]*)*}", "{$1}").replaceAll("/+", "/");
        result = result.startsWith("/") ? result.substring(1) : result;
        return result.endsWith("/") ? result.substring(0, result.length() - 1) : result;
    }

    private Type resolve(String name, Type context) {
        if (name == null || context == null) {
            return null;
        }
        if (types.containsKey(name)) {
            return types.get(name);
        }
        String first = name.contains(".") ? name.substring(0, name.indexOf('.')) : name;
        String rest = name.contains(".") ? name.substring(name.indexOf('.')) : "";
        for (Type t = context; t != null; t = t.outer == null ? null : types.get(t.outer)) {
            if (types.containsKey(t.fqn + "." + first)) {
                return types.get(t.fqn + "." + name);
            }
            Type inherited = inheritedNested(t, first, new HashSet<>());
            if (inherited != null) {
                return types.get(inherited.fqn + rest);
            }
        }
        Unit unit = context.unit;
        if (unit.imports().containsKey(first)) {
            return types.get(unit.imports().get(first) + rest);
        }
        if (types.containsKey(unit.pkg() + "." + name)) {
            return types.get(unit.pkg() + "." + name);
        }
        for (String w : unit.wildcards()) {
            if (types.containsKey(w + "." + name)) {
                return types.get(w + "." + name);
            }
        }
        return null;
    }

    private Type inheritedNested(Type t, String simpleName, Set<String> seen) {
        if (!seen.add(t.fqn)) {
            return null;
        }
        for (String s : supertypes(t)) {
            Type st = resolveDirect(s, t);
            if (st != null) {
                Type nested = types.get(st.fqn + "." + simpleName);
                if (nested != null) {
                    return nested;
                }
                Type deeper = inheritedNested(st, simpleName, seen);
                if (deeper != null) {
                    return deeper;
                }
            }
        }
        return null;
    }

    /** Resolves a supertype's name without looking into supertypes, which would recurse. */
    private Type resolveDirect(String name, Type context) {
        Unit unit = context.unit;
        for (String candidate : new String[]{name, unit.imports().get(name), unit.pkg() + "." + name,
                context.outer == null ? null : context.outer + "." + name}) {
            if (candidate != null && types.containsKey(candidate)) {
                return types.get(candidate);
            }
        }
        for (String w : unit.wildcards()) {
            if (types.containsKey(w + "." + name)) {
                return types.get(w + "." + name);
            }
        }
        return null;
    }

    /** The methods of a type with those of its supertypes that it does not override with annotations of its own. */
    private List<Map.Entry<Type, Method>> methods(Type type) {
        List<Map.Entry<Type, Method>> result = new ArrayList<>();
        collect(type, result, new HashSet<>());
        return result;
    }

    private void collect(Type type, List<Map.Entry<Type, Method>> result, Set<String> seen) {
        if (type == null || !seen.add(type.fqn)) {
            return;
        }
        Set<String> annotated = new HashSet<>();
        for (Method m : type.methods) {
            result.add(Map.entry(type, m));
            if (m.verb() != null || m.hasPath()) {
                annotated.add(m.name());
            }
        }
        for (String s : supertypes(type)) {
            List<Map.Entry<Type, Method>> inherited = new ArrayList<>();
            collect(resolve(s, type), inherited, seen);
            inherited.stream().filter(e -> !annotated.contains(e.getValue().name())).forEach(result::add);
        }
    }

    private boolean isResource(Type type) {
        return type != null && (type.path != null || methods(type).stream().anyMatch(e -> e.getValue().verb() != null || e.getValue().hasPath()));
    }

    private boolean implementsType(Type t, String simpleName, Set<String> seen) {
        if (t == null || !seen.add(t.fqn)) {
            return false;
        }
        for (String s : supertypes(t)) {
            if (simple(s).equals(simpleName) || implementsType(resolve(s, t), simpleName, seen)) {
                return true;
            }
        }
        return false;
    }

    private boolean hasId(Type t) {
        for (Type c = t; c != null; c = resolve(c.superclass, c)) {
            if (c.id != null) {
                return true;
            }
        }
        return false;
    }

    private String providerId(Type t) {
        for (Type c = t; c != null; c = resolve(c.superclass, c)) {
            if (c.id != null) {
                String id = eval(c.id, c, 0);
                if (id == null) {
                    unresolved.add("provider ID " + c.id + " in " + c.fqn);
                    return "{" + c.id + "}";
                }
                return id;
            }
        }
        unresolved.add("provider ID of " + t.fqn);
        return "{unresolved-id}";
    }

    /**
     * The types that declare a write method that the walk did not reach, for the review; an implementation of a reached
     * type counts as reached, since its methods repeat the annotations of the type it implements.
     */
    private Set<String> unreached() {
        Set<String> result = new TreeSet<>();
        for (Type t : types.values()) {
            if (!visited.contains(t.fqn) && supertypes(t).stream().map(st -> resolve(st, t)).noneMatch(st -> st != null && visited.contains(st.fqn))
                    && t.methods.stream().anyMatch(m -> m.verb() != null && !READS.contains(m.verb()))) {
                result.add(t.fqn);
            }
        }
        return result;
    }

    private void walk() {
        for (Type t : List.copyOf(types.values())) {
            if (t.path != null && t.outer == null) {
                visit(t, "/" + path(t.path, t), new ArrayList<>());
            }
        }
        for (Type t : List.copyOf(types.values())) {
            boolean admin = implementsType(t, "AdminRealmResourceProviderFactory", new HashSet<>());
            boolean realm = !admin && implementsType(t, "RealmResourceProviderFactory", new HashSet<>());
            if (admin || realm) {
                String prefix = (admin ? "/admin/realms/{realm}/" : "/realms/{realm}/") + providerId(t);
                providers.add((admin ? "admin " : "realm ") + providerId(t) + " " + t.fqn);
                Set<Type> resources = new LinkedHashSet<>();
                providerResources(t, resources, new HashSet<>());
                if (resources.isEmpty()) {
                    unresolved.add("resources of the provider " + t.fqn);
                }
                for (Type r : resources) {
                    visit(r, prefix, new ArrayList<>());
                }
            }
        }
    }

    /** The resource classes that a provider factory creates, directly or through the providers it creates. */
    private void providerResources(Type t, Set<Type> resources, Set<String> seen) {
        if (t == null || !seen.add(t.fqn)) {
            return;
        }
        List<String> created = new ArrayList<>(t.created);
        for (Type nested : types.values()) {
            if (t.fqn.equals(nested.outer)) {
                created.addAll(nested.created);
            }
        }
        for (Map.Entry<Type, Method> e : methods(t)) {
            if (e.getValue().returned().contains("this") && isResource(t)) {
                resources.add(t);
            }
        }
        for (String name : created) {
            Type c = resolve(name, t);
            if (c == null) {
                continue;
            }
            if (isResource(c)) {
                resources.add(c);
            } else {
                providerResources(c, resources, seen);
            }
        }
    }

    private void hinted(Hint hint, String path, List<String> stack) {
        for (Type t : List.copyOf(types.values())) {
            if (hint.factory() != null && !implementsType(t, hint.factory(), new HashSet<>())) {
                continue;
            }
            Set<Type> resources = new LinkedHashSet<>();
            for (Map.Entry<Type, Method> e : methods(t)) {
                if (e.getValue().name().equals(hint.create())) {
                    for (String name : e.getValue().created()) {
                        Type c = resolve(name, e.getKey());
                        if (c != null && isResource(c)) {
                            resources.add(c);
                        } else if (c != null) {
                            providerResources(c, resources, new HashSet<>());
                        }
                    }
                }
            }
            if (resources.isEmpty()) {
                continue;
            }
            String mount = path;
            if (hint.byId()) {
                int start = path.lastIndexOf('{');
                mount = path.substring(0, start) + providerId(t) + path.substring(path.indexOf('}', start) + 1);
            }
            for (Type r : resources) {
                visit(r, mount, stack);
            }
        }
    }

    /**
     * The resource classes that a locator returns: its declared return type when that is a resource, otherwise the
     * resource classes it creates, itself when it returns {@code this}, and those that the helper methods it calls return.
     */
    private void returnedResources(Type type, Type owner, Method m, Set<Type> targets, Set<String> seen) {
        if (!seen.add(owner.fqn + "." + m.name())) {
            return;
        }
        Type declared = resolve(m.returnType(), owner);
        if (declared != null && isResource(declared)) {
            targets.add(declared);
            return;
        }
        for (String name : m.created()) {
            Type c = resolve(name, owner);
            if (c != null && isResource(c)) {
                targets.add(c);
            }
        }
        if (m.returned().contains("this")) {
            targets.add(type);
        }
        for (Map.Entry<Type, Method> e : methods(type)) {
            Method helper = e.getValue();
            if (m.calls().contains(helper.name()) && helper.verb() == null && !helper.hasPath()) {
                returnedResources(type, e.getKey(), helper, targets, seen);
            }
        }
    }

    private void visit(Type type, String prefix, List<String> stack) {
        if (stack.contains(type.fqn) || stack.size() > 25) {
            return;
        }
        stack.add(type.fqn);
        for (Map.Entry<Type, Method> e : methods(type)) {
            visited.add(e.getKey().fqn);
            Type owner = e.getKey();
            Method m = e.getValue();
            String segment = m.path() == null ? "" : path(m.path(), owner);
            String path = segment.isEmpty() ? prefix : prefix + "/" + segment;
            if (m.verb() != null) {
                if (!READS.contains(m.verb())) {
                    lines.computeIfAbsent(m.verb() + " " + path, k -> new TreeSet<>()).add(owner.fqn + "." + m.name());
                }
            } else if (m.hasPath()) {
                String key = simple(owner.fqn) + "." + m.name();
                if (COVERED.contains(key)) {
                    continue;
                }
                Set<Type> targets = new LinkedHashSet<>();
                returnedResources(type, owner, m, targets, new HashSet<>());
                if (targets.isEmpty() && HINTS.containsKey(key)) {
                    hinted(HINTS.get(key), path, stack);
                } else if (targets.isEmpty()) {
                    unresolved.add("locator " + owner.fqn + "." + m.name() + " at " + path + " returning " + m.returnType());
                }
                List<String> mounts = new ArrayList<>();
                if (EXPANSIONS.containsKey(key)) {
                    int start = path.lastIndexOf('{');
                    for (Type f : List.copyOf(types.values())) {
                        if (implementsType(f, EXPANSIONS.get(key), new HashSet<>()) && hasId(f)) {
                            mounts.add(path.substring(0, start) + providerId(f) + path.substring(path.indexOf('}', start) + 1));
                        }
                    }
                } else {
                    mounts.add(path);
                }
                for (String mount : mounts) {
                    for (Type t : targets) {
                        visit(t, mount, stack);
                    }
                }
            }
        }
        stack.remove(stack.size() - 1);
    }
}
