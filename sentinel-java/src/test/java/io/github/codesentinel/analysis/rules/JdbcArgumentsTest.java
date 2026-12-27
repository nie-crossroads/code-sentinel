package io.github.codesentinel.analysis.rules;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;
import io.github.codesentinel.core.model.ReviewSnapshot.Side;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class JdbcArgumentsTest {
    private static final String IMPORT = "import org.springframework.jdbc.core.JdbcTemplate;";
    private static final String RECEIVER = """
            class Direct {
                private JdbcTemplate db;
                int run(String sql, int zone, int item) {
                    return db.update(sql, zone, item);
                }
            }
            """;
    private static final String SOURCE = """
            class Shipment {
                private Store store;
                int run(String sql, Ticket ticket) {
                    return store.send(sql, ticket.place(), ticket.code());
                }
            }
            """;
    private static final String TICKET = "class Ticket { int place() { return 2; } int code() { return 14; } }";
    private static final String METHOD = "int send(String sql, int x, int y) { return db.update(sql, y, x); }";
    private static final String STORE = IMPORT + "final class Store { private final JdbcTemplate db;"
            + "Store(JdbcTemplate db) { this.db=db; } " + METHOD + "}";

    private record Input(MethodCallExpr call, SnapshotSymbols index) {
        SnapshotSymbols.Decl target() {
            return index.resolve(call).map(m -> index.definition(m.getQualifiedSignature())).orElse(null);
        }
        Optional<List<Expression>> values() { return JdbcArguments.values(call, target()); }
    }

    private static Input parsed(String... files) {
        var parser = new JavaParser(new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_25));
        var units = new ArrayList<SourceUnit>();
        for (String code : files) {
            var tree = parser.parse(code).getResult().orElseThrow();
            units.add(new SourceUnit("fixed", tree.getType(0).getNameAsString() + ".java", Side.NEW, code, tree, List.of()));
        }
        var index = new SnapshotSymbols(units);
        var method = units.getFirst().tree().getTypes().stream().flatMap(t -> t.getMethodsByName("run").stream())
                .findFirst().orElseThrow();
        var statement = method.getBody().orElseThrow().getStatements().getLast().orElseThrow();
        var expression = statement.isReturnStmt() ? statement.asReturnStmt().getExpression().orElseThrow()
                : statement.asExpressionStmt().getExpression();
        return new Input(expression.asMethodCallExpr(), index);
    }

    @Test
    void directExplicitSpringImportAndQualifiedOperationsRecognizeOnlyApiNames() {
        for (var input : List.of(parsed(IMPORT + RECEIVER), parsed(IMPORT + RECEIVER.replace("db.update", "this.db.update")))) {
            assertEquals("org.springframework.jdbc.core.JdbcTemplate.update", JdbcArguments.jdbcSymbol(input.call));
            assertEquals(List.of("zone", "item"), input.values().orElseThrow().stream().map(Object::toString).toList());
        }
        var operations = parsed(RECEIVER.replace("JdbcTemplate", "org.springframework.jdbc.core.JdbcOperations"));
        assertEquals("org.springframework.jdbc.core.JdbcOperations.update", JdbcArguments.jdbcSymbol(operations.call));
        assertEquals(2, operations.values().orElseThrow().size());
    }

    @Test
    void preservesCallerExpressionsAndAppliesForwarderPermutation() {
        var input = parsed(SOURCE, STORE, TICKET);
        assertNotNull(input.target());
        assertNull(JdbcArguments.jdbcSymbol(input.call));
        var ordered = input.values().orElseThrow();
        assertSame(input.call.getArgument(2), ordered.getFirst());
        assertSame(input.call.getArgument(1), ordered.getLast());
        assertTrue(JdbcArguments.values(input.call, null).isEmpty());
        var straight = parsed(SOURCE, STORE.replace("db.update(sql, y, x)", "db.update(sql, x, y)"), TICKET);
        assertSame(straight.call.getArgument(1), straight.values().orElseThrow().getFirst());
    }

    @Test
    void dispatchesByActualOverloadAndRefusesUnrelatedDeclarations() {
        String extra = "int send(String sql, long x, long y) { return db.update(sql, x, y); }";
        var input = parsed(SOURCE, STORE.replace(METHOD, extra + METHOD), TICKET);
        var other = input.index.definition("Store.send(java.lang.String, long, long)");
        assertNotNull(other);
        assertTrue(JdbcArguments.values(input.call, other).isEmpty());
        assertSame(input.call.getArgument(2), input.values().orElseThrow().getFirst());
    }

    @Test
    void ambiguousNumericWideningProvidesNoMapping() {
        String overloads = METHOD.replace("int x", "long x") + METHOD.replace("int y", "long y");
        assertTrue(parsed(SOURCE, STORE.replace(METHOD, overloads), TICKET).values().isEmpty());
    }

    @Test
    void acceptsVoidWrapperAndThreeValueRotation() {
        var input = parsed("""
                class Shipment {
                    private Store store;
                    void run(String sql, int id, int place, int amount) { store.send(sql, id, place, amount); }
                }
                """, STORE.replace(METHOD,
                "void send(String sql, int x, int y, int z) { this.db.update(sql, y, z, x); }"));
        assertEquals(List.of("place", "amount", "id"), input.values().orElseThrow().stream()
                .map(Object::toString).toList());
    }

    @Test
    void sameTypedSqlAndValuesMustStillPreserveSqlPosition() {
        String method = "int send(String sql, String x, String y) { return db.update(x, sql, y); }";
        var input = parsed(SOURCE.replace("Ticket ticket", "String x, String y")
                .replace("ticket.place(), ticket.code()", "x, y"), STORE.replace(METHOD, method));
        assertNotNull(input.target());
        assertTrue(input.values().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return db.update(sql, x, x);",
            "return db.update(sql, y, 1);",
            "return db.update(sql, -y, x);",
            "return db.update(sql + \" extra\", y, x);",
            "return db.update(sql, y, x, y);",
            "return db.update(sql, y);",
            "x = y; return db.update(sql, x, y);",
            "return db.query(sql, y, x);",
            "return db.update(sql, y, x) + 1;",
            "return next.update(sql, x, y);",
            "return db.update(sql, new Object[]{x, y});"
    })
    void rejectsTransformedOrIncompleteForwarders(String body) {
        var input = parsed(SOURCE, STORE.replace("return db.update(sql, y, x);", body), TICKET);
        assertNotNull(input.target());
        assertTrue(input.values().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "import other.JdbcTemplate;", "import org.springframework.jdbc.core.*;",
            IMPORT + "class JdbcTemplate {}", IMPORT + "import other.JdbcTemplate;"})
    void requiresUnambiguousApiName(String header) {
        var input = parsed(header + RECEIVER);
        assertNull(JdbcArguments.jdbcSymbol(input.call));
        assertTrue(input.values().isEmpty());
    }

    @Test
    void distinguishesShadowedNamesFromAnExplicitThisReceiver() {
        var local = parsed(IMPORT + RECEIVER.replace("return db.", "Object db = null; return db."));
        var capture = IMPORT + RECEIVER.replace("run(String", "run(Object db, String");
        assertTrue(local.values().isEmpty());
        assertTrue(parsed(capture).values().isEmpty());
        assertTrue(parsed(capture.replace("return db.", "return this.db.")).values().isPresent());
        assertTrue(parsed(IMPORT + RECEIVER.replace("Direct {", "Direct<JdbcTemplate> {")).values().isEmpty());
        assertTrue(parsed(IMPORT + RECEIVER.replace("return db.", "return other.db.")).values().isEmpty());
    }

    @Test
    void skipsUnknownJdbcOverloadsAndNonStringSql() {
        for (String arguments : List.of("sql, new Object[]{zone, item}", "sql, new Object[]{zone}, new int[]{1}",
                "sql, null", "sql, x -> {}", "item, zone, item", "sql, unknown(), item", "sql")) {
            var input = parsed(IMPORT + RECEIVER.replace("update(sql, zone, item)", "update(" + arguments + ")"));
            assertTrue(input.values().isEmpty(), arguments);
        }
    }

    @Test
    void doesNotTrustLocallyDeclaredSpringLookalike() {
        String fake = "package org.springframework.jdbc.core; public class JdbcTemplate {"
                + "public int update(String sql, int a, int b) { return 0; }}";
        var input = parsed(IMPORT + RECEIVER, fake);
        assertNull(JdbcArguments.jdbcSymbol(input.call));
        assertTrue(input.values().isEmpty());
    }
}
