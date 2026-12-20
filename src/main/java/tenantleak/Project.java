package tenantleak;

import com.github.javaparser.*;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Stream;

/** Source code of a project: its entities, its repositories and what isolates each tenant. */
final class Project {
    /** How Hibernate isolates an entity: by itself (TENANT_ID), through a filter to enable (FILTER), or not at all. */
    enum Guard { TENANT_ID, FILTER, NONE }

    static final class Entity {
        String name, table, file;
        ClassOrInterfaceDeclaration type;
        String tenantField, tenantColumn;
        Guard guard = Guard.NONE;
        /** Row level security of PostgreSQL, when a policy about the tenant is enabled on the table. */
        RowSecurity security;
        final Set<String> filters = new LinkedHashSet<>();
        final Map<String, String> relations = new LinkedHashMap<>();
    }

    static final class Repository {
        String name, file;
        ClassOrInterfaceDeclaration type;
        Entity entity;
    }

    /** What the migrations say about the policies of a table. */
    static final class RowSecurity {
        boolean enabled, forced;
        String file, code = "";
        int line;
        final Map<String, Boolean> policies = new LinkedHashMap<>();

        boolean active() { return enabled && policies.containsValue(true); }
    }

    record Source(String file, CompilationUnit unit, List<com.github.javaparser.ast.comments.Comment> comments) {}

    final Path base;
    final List<Source> sources = new ArrayList<>();
    final Map<String, Entity> entities = new LinkedHashMap<>();
    final Map<String, Entity> tables = new HashMap<>();
    final Map<String, Repository> repositories = new LinkedHashMap<>();
    final Map<String, String> constants = new HashMap<>();
    final List<String> warnings = new ArrayList<>();
    final Pattern tenantName;
    final Set<String> shared;

    private final Map<String, ClassOrInterfaceDeclaration> classes = new HashMap<>();
    private final Map<String, String> files = new HashMap<>();

    /** @param tenantFields names such as organizationId; @param shared entities that belong to no tenant on purpose */
    Project(Path root, Collection<String> tenantFields, Set<String> shared) throws IOException {
        base = root.toRealPath();
        this.shared = shared;
        tenantName = Pattern.compile("(?i)(" + String.join("|", tenantFields.stream().map(f -> f.replaceAll("\\W|_", "")).flatMap(f -> f.matches("(?i)organi[sz]ationId") ? Stream.of(f, "orgId") : Stream.of(f)).toList()) + ")");
        try (Stream<Path> all = Files.walk(base)) {
            List<Path> files = all.filter(p -> p.toString().endsWith(".java") && !skip(base.relativize(p))).sorted().toList();
            for (Object o : files.parallelStream().map(this::parse).toList()) if (o instanceof Source s) sources.add(s); else warnings.add((String) o);
        }
        for (Source s : sources) for (ClassOrInterfaceDeclaration c : s.unit.findAll(ClassOrInterfaceDeclaration.class)) { classes.putIfAbsent(c.getNameAsString(), c); files.putIfAbsent(c.getNameAsString(), s.file); }
        for (Source s : sources) for (FieldDeclaration f : s.unit.findAll(FieldDeclaration.class)) for (VariableDeclarator v : f.getVariables())
            v.getInitializer().filter(i -> f.isFinal() || f.findAncestor(ClassOrInterfaceDeclaration.class).map(ClassOrInterfaceDeclaration::isInterface).orElse(false)).map(this::text).ifPresent(t -> constants.put(v.getNameAsString(), t));
        classes.forEach((n, c) -> { if (has(c, "Entity")) entity(c, files.get(n)); });
        classes.forEach((n, c) -> { if (c.isInterface()) repository(c, files.get(n)); });
        rowSecurity();
    }

    private Object parse(Path f) {
        String name = base.relativize(f).toString().replace('\\', '/');
        try {
            ParseResult<CompilationUnit> r = new JavaParser(new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21).setAttributeComments(false)).parse(f);
            if (r.isSuccessful() && r.getResult().isPresent()) return new Source(name, r.getResult().get(), r.getCommentsCollection().map(c -> List.copyOf(c.getComments())).orElse(List.of()));
        } catch (IOException e) { return "Fichier illisible, ignoré : " + name + " (" + e.getMessage() + ")"; }
        return "Fichier illisible, ignoré : " + name;
    }

    private static boolean skip(Path rel) {
        for (Path p : rel) if (p.toString().matches("target|build|out|node_modules|\\.git|\\.gradle|test|generated.*")) return true;
        return false;
    }

    static boolean has(NodeWithAnnotations<?> n, String annotation) { return n.getAnnotations().stream().anyMatch(a -> a.getName().getIdentifier().equals(annotation)); }

    static AnnotationExpr get(NodeWithAnnotations<?> n, String annotation) { return n.getAnnotations().stream().filter(a -> a.getName().getIdentifier().equals(annotation)).findFirst().orElse(null); }

    /** Value of an annotation member; "value" also covers the short form. */
    static Expression member(AnnotationExpr a, String key) {
        if (a instanceof SingleMemberAnnotationExpr s) return key.equals("value") ? s.getMemberValue() : null;
        if (a instanceof NormalAnnotationExpr n) return n.getPairs().stream().filter(p -> p.getNameAsString().equals(key)).map(MemberValuePair::getValue).findFirst().orElse(null);
        return null;
    }

    /** Text of a string expression, including concatenations and constants; null when it is not known. */
    String text(Expression e) {
        if (e instanceof StringLiteralExpr s) return s.asString();
        if (e instanceof TextBlockLiteralExpr t) return t.asString();
        if (e instanceof EnclosedExpr x) return text(x.getInner());
        if (e instanceof NameExpr n) return constants.get(n.getNameAsString());
        if (e instanceof FieldAccessExpr f) return constants.get(f.getNameAsString());
        if (e instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS) {
            String l = text(b.getLeft()), r = text(b.getRight());
            return l == null && r == null ? null : (l == null ? " ? " : l) + (r == null ? " ? " : r);
        }
        return null;
    }

    static String snake(String s) { return s.replaceAll("([a-z0-9])([A-Z])", "$1_$2").replaceAll("([A-Z])([A-Z][a-z])", "$1_$2").toLowerCase(Locale.ROOT); }

    boolean isTenant(String name) { return tenantName.matcher(name.replace("_", "")).matches(); }

    /** Does this query, method or parameter name talk about the tenant? */
    boolean mentionsTenant(String text) { return tenantName.matcher(text.replace("_", "")).find(); }

    private void entity(ClassOrInterfaceDeclaration c, String file) {
        Entity e = new Entity();
        e.type = c;
        e.file = file;
        AnnotationExpr a = get(c, "Entity"), t = get(c, "Table");
        String n = member(a, "name") == null ? null : text(member(a, "name"));
        e.name = n == null ? c.getNameAsString() : n;
        String table = t == null || member(t, "name") == null ? null : text(member(t, "name"));
        e.table = table == null ? snake(e.name) : table.toLowerCase(Locale.ROOT);
        Set<String> seen = new HashSet<>();
        for (ClassOrInterfaceDeclaration k = c; k != null && seen.add(k.getNameAsString()); k = parent(k)) {
            for (AnnotationExpr f : k.getAnnotations()) {
                if (f.getName().getIdentifier().equals("Filter")) filter(f, e);
                if (f.getName().getIdentifier().equals("Filters")) f.findAll(AnnotationExpr.class).stream().filter(x -> x.getName().getIdentifier().equals("Filter")).forEach(x -> filter(x, e));
            }
            for (FieldDeclaration f : k.getFields()) for (VariableDeclarator v : f.getVariables()) {
                if (f.isStatic() || has(f, "Transient")) continue;
                AnnotationExpr col = get(f, "JoinColumn") != null ? get(f, "JoinColumn") : get(f, "Column");
                String column = col == null || member(col, "name") == null ? null : text(member(col, "name"));
                boolean relation = has(f, "ManyToOne") || has(f, "OneToOne");
                if (has(f, "TenantId")) { e.guard = Guard.TENANT_ID; set(e, v.getNameAsString(), column); }
                else if (isTenant(v.getNameAsString()) || relation && isTenant(v.getNameAsString() + "Id") || column != null && isTenant(column)) set(e, v.getNameAsString(), column != null ? column : snake(v.getNameAsString()) + (relation ? "_id" : ""));
                if (relation && member(Objects.requireNonNullElse(get(f, "OneToOne"), a), "mappedBy") == null) e.relations.put(v.getNameAsString(), simple(v.getType()));
            }
        }
        if (e.guard == Guard.NONE && !e.filters.isEmpty()) e.guard = Guard.FILTER;
        entities.put(c.getNameAsString(), e);
        tables.put(e.table, e);
    }

    private static void set(Entity e, String field, String column) {
        if (e.tenantField != null) return;
        e.tenantField = field;
        e.tenantColumn = column != null ? column : snake(field);
    }

    /** Only a filter about the tenant isolates tenants: a soft-delete filter does not. */
    private void filter(AnnotationExpr a, Entity e) {
        String name = member(a, "name") == null ? null : text(member(a, "name")), condition = member(a, "condition") == null ? "" : Objects.toString(text(member(a, "condition")), "");
        if (name != null && (mentionsTenant(condition) || mentionsTenant(name + "Id") || name.toLowerCase(Locale.ROOT).matches(".*(tenant|organi[sz]ation).*"))) e.filters.add(name);
    }

    private ClassOrInterfaceDeclaration parent(ClassOrInterfaceDeclaration c) { return c.isInterface() || c.getExtendedTypes().isEmpty() ? null : classes.get(c.getExtendedTypes(0).getNameAsString()); }

    private static String simple(Type t) { return t instanceof ClassOrInterfaceType c ? c.getNameAsString() : t.asString(); }

    private void repository(ClassOrInterfaceDeclaration c, String file) {
        for (ClassOrInterfaceType t : c.getExtendedTypes()) {
            List<Type> args = t.getTypeArguments().map(l -> (List<Type>) new ArrayList<Type>(l)).orElse(List.of());
            if (args.isEmpty() || !entities.containsKey(simple(args.get(0)))) continue;
            Repository r = new Repository();
            r.name = c.getNameAsString();
            r.file = file;
            r.type = c;
            r.entity = entities.get(simple(args.get(0)));
            repositories.put(r.name, r);
            return;
        }
    }

    private static final Pattern SECURITY = Pattern.compile("(?is)\\balter\\s+table\\s+(?:if\\s+exists\\s+)?(?:only\\s+)?([\\w.\"%]+)\\s+(enable|disable|force|no\\s+force)\\s+row\\s+level\\s+security"
        + "|\\bcreate\\s+policy\\s+([\\w\"]+)\\s+on\\s+([\\w.\"%]+)([^;]*)|\\bdrop\\s+policy\\s+(?:if\\s+exists\\s+)?([\\w\"]+)\\s+on\\s+([\\w.\"]+)");

    /** Reads the policies from the SQL and the changelogs of the project, in the order of their names. */
    private void rowSecurity() throws IOException {
        List<Path> scripts;
        try (Stream<Path> all = Files.walk(base)) { scripts = all.filter(p -> p.toString().toLowerCase(Locale.ROOT).matches(".*\\.(sql|xml|ya?ml)") && !skip(base.relativize(p)) && Files.isRegularFile(p)).sorted().toList(); }
        for (Path f : scripts) {
            String text = new String(Files.readAllBytes(f), java.nio.charset.StandardCharsets.UTF_8);
            String low = text.toLowerCase(Locale.ROOT);
            if (!low.contains("policy") && !low.contains("security")) continue;
            // Comments are blanked, not removed, so that the line numbers stay right.
            text = Pattern.compile("--[^\\n]*|/\\*.*?\\*/|<!--.*?-->", Pattern.DOTALL).matcher(text).replaceAll(m -> m.group().replaceAll("[^\\n]", " "));
            for (Matcher m = SECURITY.matcher(text); m.find(); ) {
                String table = m.group(1) != null ? m.group(1) : m.group(4) != null ? m.group(4) : m.group(7);
                table = table.replace("\"", "").toLowerCase(Locale.ROOT);
                // EXECUTE format('ALTER TABLE %I …', t) in a loop: the tables are the names listed in the same block.
                Set<Entity> concerned = new LinkedHashSet<>();
                if (table.contains("%")) { for (Matcher n = Pattern.compile("'(\\w+)'").matcher(around(text, m.start())); n.find(); ) if (tables.containsKey(n.group(1).toLowerCase(Locale.ROOT))) concerned.add(tables.get(n.group(1).toLowerCase(Locale.ROOT))); }
                else if (tables.containsKey(table.substring(table.lastIndexOf('.') + 1))) concerned.add(tables.get(table.substring(table.lastIndexOf('.') + 1)));
                for (Entity e : concerned) {
                    if (e.security == null) e.security = new RowSecurity();
                    RowSecurity r = e.security;
                    if (m.group(2) != null) {
                        switch (m.group(2).toLowerCase(Locale.ROOT).replaceAll("\\s+", " ")) { case "enable" -> r.enabled = true; case "disable" -> r.enabled = false; case "force" -> r.forced = true; default -> r.forced = false; }
                    } else if (m.group(3) != null) r.policies.put(m.group(3), mentionsTenant(m.group(5)) || m.group(5).toLowerCase(Locale.ROOT).contains("tenant"));
                    else r.policies.remove(m.group(6));
                    if (m.group(2) == null && m.group(3) == null) continue;
                    r.file = base.relativize(f).toString().replace('\\', '/');
                    r.line = (int) text.substring(0, m.start()).chars().filter(c -> c == '\n').count() + 1;
                    r.code = m.group().strip();
                }
            }
        }
    }

    /** The DO block or the function that contains this position. */
    private static String around(String text, int at) {
        for (Matcher b = Pattern.compile("(?s)(\\$\\w*\\$).*?\\1").matcher(text); b.find(); ) if (b.start() <= at && at < b.end()) return b.group();
        return "";
    }

    boolean belongsToTenant(Entity e) { return e != null && e.tenantField != null && !shared.contains(e.name); }

    /** Can a query reach the rows of another tenant, unless something in the code limits it? */
    boolean exposed(Entity e) { return belongsToTenant(e) && (e.security == null || !e.security.active()); }
}
