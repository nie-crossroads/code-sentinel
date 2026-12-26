package io.github.codesentinel.analysis;

import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.review.GroupPlanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.stream.Stream;

import static io.github.codesentinel.core.model.CodeEvidence.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.Side.*;
import static org.junit.jupiter.api.Assertions.*;

class JavaCodeAnalyzerTest {
    private final JavaCodeAnalyzer analyzer = new JavaCodeAnalyzer();

    private static Path resource(String path) throws Exception {
        return Path.of(Objects.requireNonNull(JavaCodeAnalyzerTest.class.getResource("/" + path)).toURI());
    }

    private static Map<String, String> files(String sample) throws Exception {
        var root = resource("fixtures/" + sample);
        var result = new TreeMap<String, String>();
        try (var paths = Files.walk(root)) {
            for (var file : paths.filter(Files::isRegularFile).toList()) {
                result.put(root.relativize(file).toString().replace('\\', '/'), Files.readString(file));
            }
        }
        return result;
    }

    private static ReviewSnapshot snapshot(Map<String, String> files, Set<String> targets) {
        var changes = targets.stream().sorted().map(path -> new ReviewSnapshot.Change(null, path,
                ReviewSnapshot.Selection.INCLUDED, null, List.of(new ReviewSnapshot.Hunk(0, 0, 1,
                Math.max(1, (int) files.get(path).lines().count()))))).toList();
        return new ReviewSnapshot("fixture", "EMPTY_TREE", "index", changes, new ReviewSnapshot.Reader() {
            public Set<String> paths(ReviewSnapshot.Side side) { return side == NEW ? files.keySet() : Set.of(); }
            public Optional<String> readFile(String path, ReviewSnapshot.Side side) {
                assertEquals(NEW, side);
                return Optional.ofNullable(files.get(path));
            }
        });
    }

    private CodeAnalysis analyze(Map<String, String> files) {
        return analyzer.analyze(snapshot(files, files.keySet()));
    }

    private static ReviewPlan plan(ReviewSnapshot snapshot) {
        return new ReviewPlan(new ReviewRequest(ReviewRequest.Scope.STAGED, null, null, false, false,
                Set.of(ReviewRequest.Format.JSON), Set.of("java", "springTransaction"),
                new ReviewRequest.Budget(1, Duration.ofSeconds(5))), snapshot);
    }

    @Test
    void j01BindsOnlyMatchingSignatureAndPartitionsTargets() throws Exception {
        var sources = files("binding");
        var snapshot = snapshot(sources, sources.keySet());
        var analysis = analyzer.analyze(snapshot);
        String method = "sample.CardFee.fee(java.lang.String)";
        assertTrue(analysis.failures().isEmpty());
        var declaration = analysis.findDefinition(method, NEW).orElseThrow();
        assertEquals("CardFee.java", declaration.path());
        assertEquals(3, declaration.startLine());
        assertEquals(6, declaration.endLine());
        assertTrue(declaration.changed());
        assertEquals(2, analysis.findReferences(method, NEW).size(), () -> analysis.evidence().toString());
        assertEquals(List.of(method), analysis.findImplementations("sample.Fee.fee(java.lang.String)", NEW)
                .stream().map(CodeEvidence::caller).toList());
        assertTrue(analysis.findDefinition(method, OLD).isEmpty());
        assertTrue(analysis.findReferences("sample.TaxFee.fee(int)", NEW).isEmpty());
        assertTrue(analysis.findReferences("sample.CardFee.fee(int)", NEW).isEmpty());
        assertTrue(analysis.links().stream().anyMatch(l -> l.relation() == CodeAnalysis.Relation.TEST));
        for (var item : analysis.evidence()) {
            assertEquals(snapshot.id(), item.snapshotId());
            assertTrue(sources.get(item.path()).contains(item.snippet()));
        }
        var groups = new GroupPlanner().plan(plan(snapshot), analysis);
        assertEquals(2, groups.size());
        var targets = new HashSet<String>();
        for (var group : groups) for (var path : group.targets()) assertTrue(targets.add(path));
        assertEquals(sources.keySet(), targets);
        assertTrue(groups.stream().anyMatch(g -> g.targets().containsAll(Set.of("Fee.java", "CardFee.java", "Checkout.java"))));
        var split = new GroupPlanner(2, 65536).plan(plan(snapshot), analysis);
        var pair = split.stream().filter(g -> g.targets().contains("CardFee.java")).findFirst().orElseThrow();
        assertEquals(Set.of("Fee.java", "CardFee.java"), pair.targets());
        assertTrue(pair.context().contains("Checkout.java"));
        assertTrue(analysis.byGroup(snapshot, split).get(pair.id()).stream().noneMatch(e -> e.path().equals("TaxFee.java")));
        assertTrue(snapshot.readerFor(pair).readFile("Checkout.java", NEW).isPresent());
        assertThrows(IllegalArgumentException.class, () -> snapshot.readerFor(pair).readFile("TaxFee.java", NEW));
        System.out.printf("J01 %s lines 3-6, references=2, wrong bindings=0, targets=%d groups=%d%n",
                method, targets.size(), groups.size());
    }

    @Test
    void j01UnchangedSourcesAreOnlyContext() throws Exception {
        var snapshot = snapshot(files("binding"), Set.of("CardFee.java"));
        var analysis = analyzer.analyze(snapshot);
        var group = new GroupPlanner().plan(plan(snapshot), analysis).getFirst();
        assertEquals(Set.of("CardFee.java"), group.targets());
        assertEquals(Set.of("Fee.java", "Checkout.java", "src/test/java/sample/CardFeeTest.java"), group.context());
        assertTrue(analysis.findReferences("sample.CardFee.fee(java.lang.String)", NEW).stream().noneMatch(CodeEvidence::changed));
    }

    static Stream<String> cases() throws Exception {
        return Files.readAllLines(resource("expected/evidence.tsv")).stream().filter(line -> !line.startsWith("#"));
    }

    @ParameterizedTest
    @MethodSource("cases")
    void j02AndPairedRules(String expected) throws Exception {
        var row = expected.split("\t");
        var inputs = files(row[0]);
        var analysis = analyze(inputs);
        var items = analysis.evidence().stream().filter(e -> e.kind().name().equals(row[3])).toList();
        var evidence = items.stream().filter(e -> e.path().equals(row[1]) && e.startLine() == Integer.parseInt(row[2]))
                .findFirst().orElseThrow(() -> new AssertionError(analysis.evidence()));
        assertEquals(row[4], evidence.reason().name(), evidence::detail);
        assertTrue(evidence.detail().contains(row[5]), evidence::detail);
        assertTrue(inputs.get(row[1]).contains(evidence.snippet()));
        if (row[0].equals("db-batch")) assertTrue(items.stream().noneMatch(e -> e.detail().contains("循环内 SQL")));
        if (row[0].startsWith("tx-") && !row[0].equals("tx-missing")) {
            assertTrue(evidence.detail().contains("@Transactional"));
            assertTrue(evidence.caller().endsWith(".pay()"));
            assertTrue(evidence.symbol().endsWith(".save()"));
            assertEquals(Resolution.UNKNOWN, evidence.resolution());
        }
        System.out.printf("J02/%s %s:%d %s %s %s%n", row[0], row[1], evidence.startLine(),
                evidence.reason(), evidence.snippet(), evidence.detail());
    }

    @Test
    void j03NoInventedSymbolsOnMissingTypesLombokOrSyntaxErrors() throws Exception {
        var analysis = analyze(files("degraded"));
        assertEquals(Set.of("Unreadable.java"), analysis.failures().keySet());
        for (var entry : Map.of("Generated.java", Reason.DYNAMIC, "Missing.java", Reason.MISSING_DEPENDENCY,
                "Unsupported.java", Reason.SYNTAX).entrySet()) {
            var item = analysis.evidence().stream().filter(e -> e.path().equals(entry.getKey())
                    && e.reason() == entry.getValue()).findFirst().orElseThrow();
            assertNull(item.symbol());
            assertEquals(Resolution.UNKNOWN, item.resolution());
            System.out.printf("J03 %s %s %s%n", item.path(), item.reason(), item.detail());
        }
        assertTrue(analysis.findDefinition("sample.Generated.getName()", NEW).isEmpty());
        assertTrue(analysis.findDefinition("Unsupported.work()", NEW).isEmpty());
        System.out.println("J03 failed=" + analysis.failures());
    }

    @Test
    void doesNotReadExcludedContextAndMarksEmptyOrUnavailableFilesFailed() {
        var change = new ReviewSnapshot.Change(null, "A.java");
        var snapshot = new ReviewSnapshot("id", "empty", "index", List.of(change), new ReviewSnapshot.Reader() {
            public Set<String> paths(ReviewSnapshot.Side side) {
                return Set.of("A.java", "secrets/Secret.java", "target/Generated.java");
            }
            public Optional<String> readFile(String path, ReviewSnapshot.Side side) {
                assertEquals("A.java", path);
                return Optional.empty();
            }
        });
        assertEquals(Set.of("A.java"), analyzer.analyze(snapshot).failures().keySet());
        assertEquals(Set.of("B.java"), analyze(Map.of("B.java", "   ")).failures().keySet());
    }

    @Test
    void interfaceOverloadsKeepImplementationsSeparateFromRuntimeDispatch() {
        var result = analyze(Map.of(
                "Price.java", "interface Price { default int cost(String s){return 0;} default int cost(int i){return 0;} }",
                "A.java", "class A implements Price { public int cost(String s){return 1;} }",
                "B.java", "class B implements Price { public int cost(int i){return 2;} }",
                "Caller.java", "class Caller { int pay(Price p) { return p.cost(42); } }"));
        assertEquals(1, result.findReferences("Price.cost(int)", NEW).size());
        assertTrue(result.findReferences("Price.cost(java.lang.String)", NEW).isEmpty());
        assertEquals(List.of("B.cost(int)"), result.findImplementations("Price.cost(int)", NEW)
                .stream().map(CodeEvidence::caller).toList());
        assertTrue(result.findReferences("B.cost(int)", NEW).isEmpty());
    }

    @Test
    void nullOverloadAndDuplicateTypesCannotInventUniqueBindings() {
        var overloads = analyze(Map.of("X.java",
                "class X { void run(String x){} void run(Integer x){} void go(){run(null);} }"));
        assertTrue(overloads.evidence().stream().anyMatch(e -> e.kind() == Kind.CALL
                && e.reason() == Reason.AMBIGUOUS && e.symbol() == null));
        var duplicates = analyze(Map.of("a/Foo.java", "class Foo { void run(){} }",
                "b/Foo.java", "class Foo { void run(){} }", "X.java", "class X { void go(Foo f){f.run();} }"));
        assertTrue(duplicates.findDefinition("Foo", NEW).isEmpty());
        assertTrue(duplicates.findDefinition("Foo.run()", NEW).isEmpty());
        assertTrue(duplicates.findReferences("Foo.run()", NEW).isEmpty());
    }

    @Test
    void mapsAnInteriorEditToTheMethodAndExactChangedText() {
        String text = "class X {\n void unchanged() {}\n void run(){\n" + "  // ...\n".repeat(50)
                + "  int price = 10;\n }\n}\n";
        var change = new ReviewSnapshot.Change("X.java", "X.java", ReviewSnapshot.Selection.INCLUDED, null,
                List.of(new ReviewSnapshot.Hunk(53, 0, 54, 1)));
        var snapshot = new ReviewSnapshot("v", "head", "index", List.of(change), (p, side) -> Optional.of(text));
        var analysis = analyzer.analyze(snapshot);
        assertTrue(analysis.findDefinition("X.run()", NEW).orElseThrow().changed());
        assertFalse(analysis.findDefinition("X.unchanged()", NEW).orElseThrow().changed());
        var edit = analysis.evidence().stream().filter(e -> e.kind() == Kind.CHANGE).findFirst().orElseThrow();
        assertEquals("X.run()", edit.symbol());
        assertEquals("  int price = 10;", edit.snippet());
        assertEquals(54, edit.startLine());
    }

    @Test
    void deletedMethodUsesOriginalSourceAndLineNumbers() {
        var change = new ReviewSnapshot.Change("A.java", "A.java", ReviewSnapshot.Selection.INCLUDED, null,
                List.of(new ReviewSnapshot.Hunk(2, 1, 1, 0)));
        var snapshot = new ReviewSnapshot("v", "base", "index", List.of(change), (p, side) ->
                Optional.of(side == OLD ? "class A {\r\n\tvoid gone() {}\r\n}" : "class A {}"));
        var result = analyzer.analyze(snapshot);
        var method = result.findDefinition("A.gone()", OLD).orElseThrow();
        assertEquals(2, method.startLine());
        assertTrue(method.changed());
        assertEquals("void gone() {}", method.snippet());
        assertTrue(result.findDefinition("A.gone()", NEW).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "class Example { Runnable task = () -> {}; }",
            "record Example(String value) {}",
            "class Example { int length(Object o) { return switch(o) { case String s -> s.length(); default -> 0; }; } }",
            "class Example { Example(int n) { if(n < 0) throw new IllegalArgumentException(); super(); } }"
    })
    void java8Through25Examples(String source) {
        var result = analyze(Map.of("Example.java", source));
        assertTrue(result.findDefinition("Example", NEW).isPresent(), result::toString);
    }
}
