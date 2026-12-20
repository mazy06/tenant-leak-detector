package tenantleak;

import static org.junit.jupiter.api.Assertions.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DetectorTest {
    private static final String BARE = "@Entity class Invoice { @Id Long id; Long tenantId; String number; }";
    private static final String GUARDED = "@Entity class Invoice { @Id Long id; @TenantId String tenantId; String number; }";
    private static final String FILTERED = "@Entity @Filter(name = \"tenantFilter\", condition = \"tenant_id = :tenantId\") class Invoice { @Id Long id; Long tenantId; }";
    private static final String ENABLE = "class Enable { void on(Session s) { s.enableFilter(\"tenantFilter\"); } }";

    @TempDir Path dir;

    private List<Finding> findings(String... classes) throws IOException {
        for (int i = 0; i < classes.length; i++) Files.writeString(dir.resolve("C" + i + ".java"), classes[i]);
        return new Detector(new Project(dir, List.of("tenantId", "organizationId"), Set.of("Country"))).run();
    }

    private List<String> rules(String... classes) throws IOException { return findings(classes).stream().map(Finding::rule).filter(r -> !r.equals("TL002")).sorted().toList(); }

    private static String repo(String body) { return "interface InvoiceRepository extends JpaRepository<Invoice, Long> { " + body + " }"; }

    private static String service(String body) { return "@Service class S { private final InvoiceRepository repo; EntityManager em; JdbcTemplate jdbc; " + body + " }"; }

    @Test void guards() throws IOException {
        assertEquals(List.of("TL002"), findings(BARE).stream().map(Finding::rule).toList());
        assertEquals(List.of(), findings(GUARDED));
        assertEquals(List.of("TL003"), findings(FILTERED).stream().map(Finding::rule).toList());
        assertEquals(List.of(), findings(FILTERED, ENABLE));
        assertEquals(List.of("TL002"), findings("@Entity @Filter(name = \"deleted\", condition = \"deleted = false\") class Invoice { @Id Long id; Long tenantId; }").stream().map(Finding::rule).toList());
    }

    @Test void guardIsInherited() throws IOException {
        assertEquals(List.of(), findings("@MappedSuperclass class Base { @TenantId String tenantId; }", "@Entity class Invoice extends Base { @Id Long id; }"));
    }

    @Test void childWithoutTenant() throws IOException {
        String line = "@Entity class InvoiceLine { @Id Long id; @ManyToOne Invoice invoice; }";
        assertEquals(List.of("TL001"), rules(GUARDED, line));
        assertEquals(List.of(), rules(GUARDED, line.replace("InvoiceLine", "Country")));
    }

    @Test void uniqueness() throws IOException {
        assertEquals(List.of("TL004"), rules(GUARDED.replace("String number", "@Column(unique = true) String number")));
        String table = "@Table(uniqueConstraints = @UniqueConstraint(columnNames = {%s\"number\"})) ";
        assertEquals(List.of("TL004"), rules(GUARDED.replace("class", table.formatted("") + "class")));
        assertEquals(List.of(), rules(GUARDED.replace("class", table.formatted("\"tenant_id\", ") + "class")));
    }

    @Test void nativeSqlIsNeverProtected() throws IOException {
        assertEquals(List.of("TL005"), rules(GUARDED, repo("@Query(value = \"select * from invoice i where i.number = :n\", nativeQuery = true) Object a(String n);")));
        assertEquals(List.of("TL005"), rules(GUARDED, repo("@Query(value = \"select tenant_id from invoice\", nativeQuery = true) Object a();")));
        assertEquals(List.of(), rules(GUARDED, repo("@Query(value = \"select * from invoice where tenant_id = :t\", nativeQuery = true) Object a(String t);")));
        assertEquals(List.of(), rules(GUARDED, repo("@Query(value = \"select * from country\", nativeQuery = true) Object a();")));
        assertEquals(List.of("TL005"), rules(GUARDED, repo(""), service("static final String Q = \"delete from \" + \"invoice\"; void a() { jdbc.update(Q); }")));
    }

    @Test void severityDependsOnReach() throws IOException {
        assertEquals(Finding.Severity.HIGH, findings(GUARDED, repo("@Query(value = \"delete from invoice\", nativeQuery = true) void a();")).get(0).severity());
        assertEquals(Finding.Severity.LOW, findings(GUARDED, repo("@Query(value = \"select * from invoice where id = :id\", nativeQuery = true) Object a(Long id);")).get(0).severity());
    }

    @Test void hqlAndDerivedQueries() throws IOException {
        String hql = repo("@Query(\"select i from Invoice i where i.number = :n\") Object a(String n);");
        assertEquals(List.of("TL006"), rules(BARE, hql));
        assertEquals(List.of(), rules(GUARDED, hql));
        assertEquals(List.of("TL006"), rules(BARE, repo("Object findByNumber(String n);")));
        assertEquals(List.of(), rules(BARE, repo("Object findByNumberAndTenantId(String n, Long t);")));
    }

    @Test void loadingById() throws IOException {
        String load = service("Invoice a(Long id) { return repo.findById(id).orElseThrow(); }");
        assertEquals(List.of(), rules(GUARDED, repo(""), load));
        assertEquals(List.of("TL007"), rules(FILTERED, repo(""), load, ENABLE));
        assertEquals(List.of("TL007"), rules(FILTERED, repo(""), service("Invoice a(Long id) { return em.find(Invoice.class, id); }"), ENABLE));
        assertEquals(List.of(), rules(FILTERED, repo(""), service("Invoice a(Long id, Long t) { var i = repo.findById(id).orElseThrow(); if (!i.getTenantId().equals(t)) throw new X(); return i; }"), ENABLE));
    }

    @Test void wholeTable() throws IOException {
        assertEquals(List.of("TL008"), rules(BARE, repo(""), service("Object a() { return repo.findAll(); }")));
        assertEquals(List.of(), rules(GUARDED, repo(""), service("Object a() { return repo.findAll(); }")));
    }

    @Test void caches() throws IOException {
        assertEquals(List.of("TL009"), rules(GUARDED, service("@Cacheable(\"c\") Invoice a(String n) { return null; }")));
        assertEquals(List.of(), rules(GUARDED, service("@Cacheable(\"c\") Invoice a(String n, String tenantId) { return null; }")));
        assertEquals(List.of("TL009"), rules(GUARDED, service("@Cacheable(value = \"c\", key = \"#n\") Invoice a(String n, String tenantId) { return null; }")));
        assertEquals(List.of(), rules(GUARDED, service("@Cacheable(\"c\") String a(String n) { return n; }")));
    }

    @Test void ignoreComment() throws IOException {
        assertEquals(List.of(), rules(GUARDED, repo("\n// tenant-ignore TL005 : tâche d'administration\n@Query(value = \"delete from invoice\", nativeQuery = true) void a();\n")));
    }

    @Test void commandLine() throws IOException {
        findings(GUARDED, repo("@Query(value = \"delete from invoice\", nativeQuery = true) void a();"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertEquals(1, Main.run(new String[] {dir.toString(), "--format", "html"}, new PrintStream(out, true, StandardCharsets.UTF_8), System.err));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("TL005"));
        PrintStream none = new PrintStream(OutputStream.nullOutputStream());
        assertEquals(0, Main.run(new String[] {dir.toString(), "--ignore", "TL005"}, none, none));
        findings(BARE);
        assertEquals(2, Main.run(new String[] {dir.toString(), "--tenant", "missing"}, none, none));
    }
}
