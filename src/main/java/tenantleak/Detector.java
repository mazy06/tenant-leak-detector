package tenantleak;

import static tenantleak.Finding.Severity.*;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import java.util.*;
import java.util.regex.*;
import tenantleak.Project.*;

/** Looks for code that can read or change the rows of another tenant. */
final class Detector {
    private static final Pattern SQL_TABLE = Pattern.compile("(?i)\\b(?:from|join|update|into)\\s+(?:only\\s+)?[\"`]?(?:\\w+[\"`]?\\.[\"`]?)?(\\w+)");
    private static final Pattern HQL_ENTITY = Pattern.compile("(?i)\\b(?:from|update|join)\\s+(?:fetch\\s+)?(#\\{#entityName}|[A-Z]\\w*)\\b");
    private static final Pattern BY_KEY = Pattern.compile("(?i)(\\b|_|\\.)id\\s*(=|in)\\s*\\(?\\s*[:?]|\\w+Id\\s*(=|in)\\s*\\(?\\s*[:?]");
    private static final Pattern IGNORE = Pattern.compile("tenant-ignore:?\\s+((?:TL\\d{3}[,\\s]*)+)");
    private static final Pattern DERIVED = Pattern.compile("^(find|read|get|query|search|stream|count|exists|delete|remove)([A-Z]\\w*)?By[A-Z].*");
    private static final Set<String> SQL_CALLS = Set.of("createNativeQuery", "createNativeMutationQuery", "query", "queryForObject", "queryForList", "queryForMap", "queryForRowSet", "queryForStream", "update", "batchUpdate", "sql", "prepareStatement");
    private static final Set<String> BY_ID = Set.of("findById", "getById", "getReferenceById", "getOne", "existsById", "deleteById", "findAllById", "deleteAllById", "deleteAllByIdInBatch");
    private static final Set<String> ALL = Set.of("findAll", "count", "deleteAll", "deleteAllInBatch");

    private final Project p;
    private final List<Finding> findings = new ArrayList<>();
    private final Set<String> enabled = new HashSet<>();
    private boolean dynamicFilter;

    Detector(Project p) { this.p = p; }

    List<Finding> run() {
        for (Source s : p.sources) for (MethodCallExpr m : s.unit().findAll(MethodCallExpr.class)) if (m.getNameAsString().equals("enableFilter") && !m.getArguments().isEmpty()) {
            String name = p.text(m.getArgument(0));
            if (name == null) dynamicFilter = true; else enabled.add(name);
        }
        p.entities.values().forEach(this::entity);
        p.repositories.values().forEach(this::repository);
        for (Source s : p.sources) { calls(s); builders(s); caches(s); }
        findings.sort(Comparator.comparing(Finding::severity).thenComparing(Finding::file).thenComparing(Finding::line));
        return findings;
    }

    // ---- Entities --------------------------------------------------------------------------

    private void entity(Entity e) {
        if (p.shared.contains(e.name)) return;
        if (e.tenantField == null) {
            e.relations.entrySet().stream().filter(r -> p.belongsToTenant(p.entities.get(r.getValue()))).findFirst().ifPresent(r ->
                add(e.file, e.type, e.name, "TL001", LOW, "Entité sans identifiant de tenant : " + e.name, "Elle dépend de " + r.getValue() + ", qui appartient à un tenant, mais rien n'isole ses propres lignes : une lecture directe les mélange.",
                    "Ajoute le champ du tenant à " + e.name + ", ou filtre toujours par " + r.getKey() + ". Si elle est vraiment commune, déclare-la avec --shared " + e.name + "."));
            return;
        }
        RowSecurity r = e.security;
        if (r != null && !r.policies.isEmpty() && !r.enabled) found("TL010", HIGH, "Politique PostgreSQL inactive sur " + e.table, r, e.name, "Une politique existe, mais la sécurité par ligne n'est pas activée sur la table, ou a été désactivée ensuite : PostgreSQL ne l'applique pas.", "ALTER TABLE " + e.table + " ENABLE ROW LEVEL SECURITY;\nALTER TABLE " + e.table + " FORCE ROW LEVEL SECURITY;");
        else if (r != null && r.active() && !r.forced) found("TL011", MEDIUM, "Politique PostgreSQL ignorée pour le propriétaire de " + e.table, r, e.name, "Sans FORCE, l'utilisateur qui possède la table n'est pas soumis à la politique. C'est souvent le cas de l'application, quand elle lance elle-même les migrations.", "ALTER TABLE " + e.table + " FORCE ROW LEVEL SECURITY;\nOu connecte l'application avec un autre utilisateur que celui des migrations, puis ignore la règle. Un superutilisateur contourne toujours la politique.");
        boolean exposed = p.exposed(e);
        if (exposed && e.guard == Guard.NONE) add(e.file, e.type, e.name, "TL002", MEDIUM, "Aucune protection automatique sur " + e.name, "L'entité a le champ " + e.tenantField + ", mais ni @TenantId ni @Filter : chaque requête doit penser à filtrer.", "Ajoute @TenantId sur " + e.tenantField + " (Hibernate 6+), ou un @Filter activé à chaque requête.");
        if (exposed && e.guard == Guard.FILTER && !dynamicFilter && e.filters.stream().noneMatch(enabled::contains)) add(e.file, e.type, e.name, "TL003", HIGH, "Filtre jamais activé sur " + e.name, "Un @Filter est inactif par défaut, et aucun enableFilter(\"" + e.filters.iterator().next() + "\") n'existe dans le code.", "Active le filtre au début de chaque requête, ou utilise autoEnabled = true (Hibernate 6.5+).");
        AnnotationExpr table = Project.get(e.type, "Table");
        Expression unique = table == null ? null : Project.member(table, "uniqueConstraints");
        if (unique != null) for (AnnotationExpr u : unique.findAll(AnnotationExpr.class)) {
            Expression cols = Project.member(u, "columnNames");
            if (cols != null && !p.mentionsTenant(cols.toString())) unique(e, u, cols.toString());
        }
        for (FieldDeclaration f : e.type.getFields()) {
            AnnotationExpr c = Project.get(f, "Column");
            if (c != null && Project.member(c, "unique") != null && Project.member(c, "unique").toString().equals("true")) unique(e, f, f.getVariable(0).getNameAsString());
        }
    }

    private void unique(Entity e, Node at, String what) {
        add(e.file, at, e.name, "TL004", LOW, "Unicité commune à tous les tenants sur " + e.name, "La valeur de " + what + " ne peut exister qu'une fois, tous tenants confondus. Un tenant est bloqué par la donnée d'un autre, et l'erreur lui révèle qu'elle existe.", "Ajoute " + e.tenantColumn + " à la contrainte. Si la valeur doit être unique partout (jeton, identifiant externe), ignore la règle.");
    }

    // ---- Repositories ----------------------------------------------------------------------

    private void repository(Repository r) {
        for (MethodDeclaration m : r.type.getMethods()) {
            if (m.isDefault() || m.isStatic()) continue;
            AnnotationExpr q = Project.get(m, "NativeQuery") != null ? Project.get(m, "NativeQuery") : Project.get(m, "Query");
            String where = r.name + "." + m.getNameAsString();
            if (q != null) {
                String text = Project.member(q, "value") == null ? null : p.text(Project.member(q, "value"));
                Expression flag = Project.member(q, "nativeQuery");
                if (text != null) query(text, flag != null && flag.toString().equals("true") || q.getNameAsString().equals("NativeQuery"), r.entity, r.file, m, where);
            } else if (DERIVED.matcher(m.getNameAsString()).matches() && p.exposed(r.entity) && r.entity.guard == Guard.NONE && !p.mentionsTenant(m.getNameAsString() + " " + m.getParameters()))
                add(r.file, m, where, "TL006", MEDIUM, "Requête sans tenant : " + where, r.entity.name + " n'a pas de protection automatique, et ni le nom ni les paramètres de la méthode ne parlent du tenant.", "Ajoute le tenant à la méthode, par exemple " + m.getNameAsString() + "And" + cap(r.entity.tenantField) + "(…), ou protège l'entité.");
        }
    }

    private void query(String text, boolean sql, Entity current, String file, Node at, String where) {
        Set<Entity> touched = new LinkedHashSet<>();
        for (Matcher m = (sql ? SQL_TABLE : HQL_ENTITY).matcher(text); m.find(); ) {
            Entity e = sql ? p.tables.get(m.group(1).toLowerCase(Locale.ROOT)) : m.group(1).startsWith("#") ? current : p.entities.get(m.group(1));
            if (p.exposed(e)) touched.add(e);
        }
        if (touched.isEmpty() || p.mentionsTenant(conditions(text))) return;
        // "where id = :id" reaches one row, or the rows of one parent: the risk depends on where the id comes from.
        boolean one = BY_KEY.matcher(text).find();
        boolean write = text.strip().toLowerCase(Locale.ROOT).matches("(?s)(update|delete).*");
        if (sql) {
            Entity e = touched.iterator().next();
            add(file, at, where, "TL005", level(write, one), (write ? "Écriture" : "Lecture") + " SQL sans tenant : " + e.table, "Hibernate n'ajoute ni @TenantId ni @Filter au SQL natif : la requête touche les lignes de tous les tenants, sauf si une autre condition les limite.", "Ajoute une condition sur " + e.tenantColumn + ".");
        } else touched.stream().filter(e -> e.guard == Guard.NONE).findFirst().ifPresent(e ->
            add(file, at, where, "TL006", level(write, one), (write ? "Écriture" : "Requête") + " HQL sans tenant : " + e.name, e.name + " n'a ni @TenantId ni @Filter : rien n'ajoute le tenant à cette requête.", "Ajoute une condition sur " + e.tenantField + ", ou protège l'entité."));
    }

    private static Finding.Severity level(boolean write, boolean one) { return write ? one ? MEDIUM : HIGH : one ? LOW : MEDIUM; }

    /** The select list naming the tenant column protects nothing: only what follows the first FROM counts. */
    private static String conditions(String text) {
        Matcher m = Pattern.compile("(?i)\\b(from|update|into)\\b").matcher(text);
        return m.find() ? text.substring(m.start()) : text;
    }

    // ---- Calls -----------------------------------------------------------------------------

    private void calls(Source s) {
        for (ClassOrInterfaceDeclaration c : s.unit().findAll(ClassOrInterfaceDeclaration.class)) {
            Map<String, Repository> vars = new HashMap<>();
            for (FieldDeclaration f : c.getFields()) for (VariableDeclarator v : f.getVariables()) { Repository r = p.repositories.get(v.getTypeAsString()); if (r != null) vars.put(v.getNameAsString(), r); }
            for (MethodCallExpr m : c.findAll(MethodCallExpr.class)) {
                if (m.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null) != c) continue;
                String name = m.getNameAsString(), where = c.getNameAsString() + m.findAncestor(MethodDeclaration.class).map(x -> "." + x.getNameAsString()).orElse("");
                if (SQL_CALLS.contains(name) && !m.getArguments().isEmpty()) {
                    String text = p.text(m.getArgument(0));
                    if (text != null && text.strip().matches("(?is)(select|update|delete|with)\\s.*")) query(text, true, null, s.file(), m, where);
                } else if (Set.of("createQuery", "createMutationQuery", "createSelectionQuery").contains(name) && !m.getArguments().isEmpty()) {
                    String text = p.text(m.getArgument(0));
                    if (text != null) query(text, false, null, s.file(), m, where);
                }
                Entity e = target(m, vars);
                if (!p.exposed(e) || e.guard == Guard.TENANT_ID) continue;
                if (BY_ID.contains(name) || Set.of("find", "getReference", "get", "load", "byId").contains(name)) {
                    if (checked(m)) continue;
                    add(s.file(), m, where, "TL007", request(c) ? HIGH : MEDIUM, "Accès par identifiant sans contrôle du tenant : " + e.name,
                        (e.guard == Guard.FILTER ? "Un @Filter ne s'applique pas à un chargement par identifiant" : e.name + " n'a pas de protection automatique") + ", et la méthode ne compare pas le tenant ensuite. Un identifiant deviné suffit pour atteindre un autre tenant.",
                        "Utilise une requête avec le tenant (findByIdAnd" + cap(e.tenantField) + "), ou vérifie " + e.tenantField + " juste après le chargement.");
                } else if (ALL.contains(name) && e.guard == Guard.NONE && m.getArguments().stream().noneMatch(a -> a.toString().toLowerCase(Locale.ROOT).contains("spec") || p.mentionsTenant(a.toString())))
                    add(s.file(), m, where, "TL008", name.startsWith("delete") ? HIGH : MEDIUM, name + "() sur toutes les lignes de " + e.name, e.name + " n'a pas de protection automatique : l'appel porte sur tous les tenants.", "Utilise une méthode qui prend le tenant en paramètre.");
            }
        }
    }

    /** Entity reached by repository.findById(…) or entityManager.find(Entity.class, …). */
    private Entity target(MethodCallExpr m, Map<String, Repository> vars) {
        Expression scope = m.getScope().orElse(null);
        if (scope instanceof FieldAccessExpr f && f.getScope().isThisExpr()) scope = f.getNameAsExpression();
        if (scope instanceof NameExpr n && vars.containsKey(n.getNameAsString())) return BY_ID.contains(m.getNameAsString()) || ALL.contains(m.getNameAsString()) ? vars.get(n.getNameAsString()).entity : null;
        boolean manager = scope != null && scope.toString().matches("(?i).*(entityManager|session|\\bem)(\\(\\))?");
        return manager && m.getArguments().size() >= 1 && m.getArgument(0) instanceof ClassExpr k ? p.entities.get(k.getTypeAsString()) : null;
    }

    /** The method compares or requires the tenant somewhere: we trust it. */
    private boolean checked(MethodCallExpr m) {
        return m.findAncestor(MethodDeclaration.class).map(d -> d.findAll(SimpleName.class).stream().anyMatch(n -> p.mentionsTenant(n.getIdentifier()) || n.getIdentifier().matches("(?i).*(tenant|check|assert|require|verify|validate|ensure|can)\\w*(access|owner|tenant|permission|organi[sz]ation)\\w*"))).orElse(false);
    }

    private static boolean request(ClassOrInterfaceDeclaration c) { return Project.has(c, "RestController") || Project.has(c, "Controller"); }

    // ---- Criteria and QueryDSL --------------------------------------------------------------

    /** Queries built in Java: the method that chooses the entity must talk about the tenant. */
    private void builders(Source s) {
        List<MethodCallExpr> starts = s.unit().findAll(MethodCallExpr.class, c -> c.getArguments().size() == 1 && Set.of("from", "selectFrom", "update", "delete").contains(c.getNameAsString()));
        if (starts.isEmpty()) return;
        List<VariableDeclarator> variables = s.unit().findAll(VariableDeclarator.class);
        // QueryDSL names the entity Invoice through the class QInvoice and its field invoice.
        Map<String, Entity> types = new HashMap<>(), q = new HashMap<>();
        for (Entity e : p.entities.values()) if (p.exposed(e) && e.guard == Guard.NONE) {
            String type = "Q" + e.type.getNameAsString(), field = Character.toLowerCase(type.charAt(1)) + type.substring(2);
            types.put(type, e);
            q.put(type + "." + field, e);
            if (s.unit().getImports().stream().anyMatch(i -> i.isStatic() && (i.getNameAsString().endsWith("." + type) && i.isAsterisk() || i.getNameAsString().endsWith("." + type + "." + field)))) q.put(field, e);
        }
        for (VariableDeclarator v : variables) {
            Entity e = types.get(v.getInitializer().filter(FieldAccessExpr.class::isInstance).map(i -> ((FieldAccessExpr) i).getScope().toString()).filter(types::containsKey).orElse(v.getTypeAsString()));
            if (e != null) q.put(v.getNameAsString(), e);
        }
        Set<MethodDeclaration> methods = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodCallExpr start : starts) {
            MethodDeclaration m = start.findAncestor(MethodDeclaration.class).orElse(null);
            if (m == null || !methods.add(m)) continue;
            String body = m.toString();
            if (p.mentionsTenant(body) || body.toLowerCase(Locale.ROOT).contains("tenant")) continue;
            Set<Entity> seen = new HashSet<>();
            for (MethodCallExpr c : m.findAll(MethodCallExpr.class)) {
                if (!Set.of("from", "selectFrom", "update", "delete").contains(c.getNameAsString()) || c.getArguments().size() != 1) continue;
                Expression a = c.getArgument(0);
                boolean criteria = a instanceof ClassExpr;
                Entity e = criteria ? c.getNameAsString().equals("from") ? p.entities.get(((ClassExpr) a).getTypeAsString()) : null : q.get(a.toString());
                if (!p.exposed(e) || e.guard != Guard.NONE || !seen.add(e)) continue;
                boolean write = criteria ? body.matches("(?s).*\\b(CriteriaDelete|CriteriaUpdate|createCriteriaDelete|createCriteriaUpdate)\\b.*") : c.getNameAsString().matches("update|delete");
                boolean one = Pattern.compile("get\\(\"(\\w+I|i)d\"\\)|_\\.(\\w+I|i)d\\b|\\.(\\w+I|i)d\\.(eq|in)\\(").matcher(body).find();
                String where = m.findAncestor(ClassOrInterfaceDeclaration.class).map(k -> k.getNameAsString() + ".").orElse("") + m.getNameAsString();
                add(s.file(), c, where, "TL006", level(write, one), (write ? "Écriture" : "Requête") + (criteria ? " Criteria" : " QueryDSL") + " sans tenant : " + e.name, e.name + " n'a ni @TenantId ni @Filter, et la méthode ne parle jamais du tenant.", "Ajoute une condition sur " + e.tenantField + ", ou protège l'entité.");
            }
        }
    }

    // ---- Caches ----------------------------------------------------------------------------

    private void caches(Source s) {
        for (MethodDeclaration m : s.unit().findAll(MethodDeclaration.class)) for (String kind : List.of("Cacheable", "CachePut")) {
            AnnotationExpr a = Project.get(m, kind);
            if (a == null || Project.member(a, "keyGenerator") != null || m.findAncestor(ClassOrInterfaceDeclaration.class).map(c -> Project.has(c, "CacheConfig") && Project.get(c, "CacheConfig").toString().contains("keyGenerator")).orElse(false)) continue;
            Expression key = Project.member(a, "key");
            String seen = key == null ? m.getParameters().toString() : key.toString();
            if (p.mentionsTenant(seen) || seen.toLowerCase(Locale.ROOT).contains("tenant")) continue;
            // Only a method that handles tenant data can leak it.
            Set<String> types = new HashSet<>();
            m.findAll(com.github.javaparser.ast.type.ClassOrInterfaceType.class).forEach(t -> types.add(t.getNameAsString()));
            String entity = types.stream().filter(t -> p.belongsToTenant(p.entities.get(t))).findFirst().orElse(null);
            boolean computed = seen.contains("T(") || seen.contains("@");
            boolean uses = p.mentionsTenant(m.getBody().map(Object::toString).orElse(""));
            if (entity == null && !uses) continue;
            String name = m.findAncestor(ClassOrInterfaceDeclaration.class).map(c -> c.getNameAsString() + ".").orElse("") + m.getNameAsString();
            add(s.file(), m, name, "TL009", uses && !computed ? HIGH : MEDIUM, "Cache partagé entre tenants : " + name, (computed ? "La clé est calculée par une méthode : vérifie qu'elle contient le tenant. Sinon" : "La clé du cache ne contient pas le tenant") + (uses && !computed ? ", alors que le résultat en dépend" : "") + (computed ? ", le premier" : " : le premier") + " tenant qui appelle la méthode remplit la réponse des autres.", "Ajoute le tenant à la clé, ou un keyGenerator qui l'ajoute partout.");
        }
    }

    // ---- Output ----------------------------------------------------------------------------

    private static String cap(String s) { return Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    private void add(String file, Node at, String where, String rule, Finding.Severity severity, String title, String why, String fix) {
        int line = at instanceof NodeWithAnnotations<?> && at instanceof com.github.javaparser.ast.nodeTypes.NodeWithSimpleName<?> n ? n.getName().getBegin().map(b -> b.line).orElse(1) : at.getBegin().map(b -> b.line).orElse(1);
        if (ignored(file, at, rule)) return;
        String code = at instanceof ClassOrInterfaceDeclaration c ? String.join("\n", c.getAnnotations().stream().map(Object::toString).toList()) + "\nclass " + c.getNameAsString() : at.toString();
        findings.add(new Finding(rule, severity, title, file, line, where, why, fix, code.length() > 900 ? code.substring(0, 900) + "…" : code));
    }

    private void found(String rule, Finding.Severity severity, String title, RowSecurity at, String where, String why, String fix) {
        findings.add(new Finding(rule, severity, title, at.file, at.line, where, why, fix, at.code));
    }

    /** A comment "tenant-ignore TL005" in the member, or right above it, silences the rule. */
    private boolean ignored(String file, Node at, String rule) {
        Node member = at;
        while (!(member instanceof BodyDeclaration<?>) && member.getParentNode().isPresent()) member = member.getParentNode().get();
        int from = member.getBegin().map(b -> b.line).orElse(0), to = at instanceof ClassOrInterfaceDeclaration c ? c.getName().getBegin().map(b -> b.line).orElse(0) : member.getEnd().map(b -> b.line).orElse(0);
        for (Comment c : p.sources.stream().filter(s -> s.file().equals(file)).findFirst().map(Source::comments).orElse(List.of())) {
            int start = c.getBegin().map(b -> b.line).orElse(0), end = c.getEnd().map(b -> b.line).orElse(0);
            if (end < from - 1 || start > to) continue;
            Matcher m = IGNORE.matcher(c.getContent());
            if (m.find() && List.of(m.group(1).trim().split("[,\\s]+")).contains(rule)) return true;
        }
        return false;
    }
}
