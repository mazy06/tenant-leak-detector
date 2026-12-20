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
import java.util.regex.Pattern;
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
        final Set<String> filters = new LinkedHashSet<>();
        final Map<String, String> relations = new LinkedHashMap<>();
    }

    static final class Repository {
        String name, file;
        ClassOrInterfaceDeclaration type;
        Entity entity;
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

    boolean belongsToTenant(Entity e) { return e != null && e.tenantField != null && !shared.contains(e.name); }
}
