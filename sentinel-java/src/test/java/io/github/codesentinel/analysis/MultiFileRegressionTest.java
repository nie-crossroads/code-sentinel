package io.github.codesentinel.analysis;

import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.review.GroupPlanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.Kind.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.Side.*;
import static java.math.RoundingMode.CEILING;
import static java.math.RoundingMode.FLOOR;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 每个目录均为独立快照。只读取样本源码，不编译或运行样本。 */
class MultiFileRegressionTest {
    private final JavaCodeAnalyzer analyzer = new JavaCodeAnalyzer();

    enum Scenario {
        SIGN("DeliveryService.java", 18, "DispatchStore.java", "LabelSigner.java"),
        EXPORT("ExportJob.java", 19, "ExportStore.java", "Archive.java"),
        METER("Tariff.java", 12, "Meter.java", "Statement.java"),
        RATE("Allowance.java", 8, "RateBook.java", "Payroll.java");

        final String target;
        final int line;
        final Set<String> context;

        Scenario(String target, int line, String... context) {
            this.target = target;
            this.line = line;
            this.context = Set.of(context);
        }

        Map<String, String> sources(boolean risk) throws Exception {
            String root = "/local-evaluation/fixtures/";
            assumeTrue(getClass().getResource(root) != null, "未安装本地多文件回归样本");
            String name = root + "mf-" + name().toLowerCase(Locale.ROOT) + (risk ? "-risk" : "-safe");
            var dir = Path.of(Objects.requireNonNull(getClass().getResource(name), name).toURI());
            var sources = new TreeMap<String, String>();
            try (var paths = Files.list(dir)) {
                for (var file : paths.filter(p -> p.toString().endsWith(".java")).toList())
                    sources.put(file.getFileName().toString(), Files.readString(file));
            }
            assertEquals(3, sources.size());
            assertTrue(sources.keySet().containsAll(context) && sources.containsKey(target));
            return Map.copyOf(sources);
        }
    }

    private ReviewSnapshot snapshot(Map<String, String> before, Map<String, String> after, List<Change> changes) {
        var sides = Map.of(OLD, before, NEW, after);
        return new ReviewSnapshot(UUID.randomUUID().toString(), before.isEmpty() ? "EMPTY_TREE" : "base",
                "index", changes, new ReviewSnapshot.Reader() {
            public Set<String> paths(Side side) { return sides.get(side).keySet(); }
            public Optional<String> readFile(String path, Side side) { return Optional.ofNullable(sides.get(side).get(path)); }
        });
    }

    private CodeAnalysis analyze(ReviewSnapshot snapshot, Set<String> targets, Set<String> context) {
        var request = new ReviewRequest(ReviewRequest.Scope.STAGED, null, null, false, false,
                Set.of(ReviewRequest.Format.JSON), Set.of("java", "springTransaction"),
                new ReviewRequest.Budget(1, Duration.ofSeconds(90), 8, 30000));
        var analysis = analyzer.analyze(snapshot);
        assertTrue(analysis.failures().isEmpty(), analysis.failures()::toString);
        var groups = new GroupPlanner().plan(new ReviewPlan(request, snapshot), analysis);
        assertEquals(1, groups.size(), analysis.links()::toString);
        var group = groups.getFirst();
        assertEquals(targets, group.targets());
        assertEquals(context, group.context());
        var reader = snapshot.readerFor(group);
        var evidence = analysis.byGroup(snapshot, groups).get(group.id());
        assertEquals(analysis.evidence().size(), evidence.size());
        for (var item : evidence) {
            assertEquals(snapshot.id(), item.snapshotId());
            assertTrue(reader.readFile(item.path(), item.side()).orElseThrow().contains(item.snippet()));
            if (context.contains(item.path())) assertFalse(item.changed());
        }
        return analysis;
    }

    @ParameterizedTest
    @EnumSource(Scenario.class)
    void groupsAllThreeAddedFilesUsingResolvedCalls(Scenario sample) throws Exception {
        for (boolean risk : List.of(true, false)) {
            var sources = sample.sources(risk);
            var changes = sources.entrySet().stream().map(entry -> new Change(null, entry.getKey(),
                    Selection.INCLUDED, null, List.of(new Hunk(0, 0, 1, (int) entry.getValue().lines().count())))).toList();
            var analysis = analyze(snapshot(Map.of(), sources, changes), sources.keySet(), Set.of());
            assertEquals(2, analysis.links().size(), analysis.links()::toString);
            assertTrue(analysis.links().stream().allMatch(link -> link.relation() == CodeAnalysis.Relation.CALL));
            assertTrue(analysis.evidence().stream().allMatch(item -> item.side() == NEW));
            checkEvidence(analysis, sample, NEW, risk);
        }
    }

    @ParameterizedTest
    @EnumSource(Scenario.class)
    void keepsUnchangedDependenciesInContextOnBothSidesOfSingleLineEdit(Scenario sample) throws Exception {
        var edit = new Change(sample.target, sample.target, Selection.INCLUDED, null,
                List.of(new Hunk(sample.line, 1, sample.line, 1)));
        for (boolean risk : List.of(true, false)) {
            var before = sample.sources(!risk);
            var after = sample.sources(risk);
            for (String path : sample.context) assertEquals(before.get(path), after.get(path));
            var original = new ArrayList<>(before.get(sample.target).lines().toList());
            var revised = new ArrayList<>(after.get(sample.target).lines().toList());
            assertNotEquals(original.remove(sample.line - 1), revised.remove(sample.line - 1));
            assertEquals(original, revised, "正反例只能相差标注的一行");

            var analysis = analyze(snapshot(before, after, List.of(edit)), Set.of(sample.target), sample.context);
            checkEvidence(analysis, sample, OLD, !risk);
            checkEvidence(analysis, sample, NEW, risk);
            for (var side : Side.values()) {
                var change = analysis.evidence().stream().filter(e -> e.side() == side && e.kind() == CHANGE)
                        .findFirst().orElseThrow();
                assertEquals(sample.target, change.path());
                assertEquals(sample.line, change.startLine());
                assertEquals(sample.line, change.endLine());
            }
        }
    }

    private void checkEvidence(CodeAnalysis analysis, Scenario sample, Side side, boolean risk) {
        switch (sample) {
            case SIGN -> checkTransaction(analysis, side, risk, "freight.LabelSigner.sign(long)", "LabelSigner.java",
                    "java.io.IOException", risk ? "Spring 默认规则不自动回滚" : "rollbackFor 明确回滚");
            case EXPORT -> checkTransaction(analysis, side, risk, "disclosure.Archive.verify(java.lang.String)", "Archive.java",
                    "java.io.FileNotFoundException", risk ? "noRollbackFor 明确不回滚" : "rollbackFor 明确回滚");
            case METER -> {
                assertEquals("Tariff.java", analysis.findReferences("utility.Meter.read()", side).getFirst().path());
                var amount = analysis.evidence().stream().filter(e -> e.side() == side && e.kind() == AMOUNT)
                        .findFirst().orElseThrow();
                assertEquals(sample.line, amount.startLine());
                assertEquals("utility.Tariff.charge(double)", amount.caller());
                assertTrue(amount.snippet().contains(risk ? "new BigDecimal(amount)" : "BigDecimal.valueOf(amount)"));
            }
            case RATE -> {
                String source = risk ? "payroll.RateBook.asDouble()" : "payroll.RateBook.asText()";
                assertTrue(analysis.findReferences(source, side).stream().anyMatch(e -> e.path().equals(sample.target)));
                assertTrue(analysis.findDefinition("payroll.RateBook.asText()", side).orElseThrow()
                        .snippet().contains("return \"0.29\""));
                var floating = analysis.evidence().stream().filter(e -> e.side() == side && e.kind() == AMOUNT
                        && e.path().equals(sample.target) && e.snippet().contains("RoundingMode.FLOOR")).toList();
                assertEquals(risk ? 1 : 0, floating.size());
                if (risk) assertFalse(floating.getFirst().detail().contains("0.11"), "不能套用向上舍入算例");
            }
        }
        if (side == NEW && (sample == Scenario.METER || sample == Scenario.RATE)) {
            var rounding = analyzer.candidates(analysis.evidence()).stream()
                    .filter(p -> p.candidate().rule().equals("CS-JAVA-001")).toList();
            assertEquals(sample == Scenario.METER && risk ? 1 : 0, rounding.size());
            if (!rounding.isEmpty()) {
                assertEquals(sample.target, rounding.getFirst().candidate().path());
                assertEquals(sample.line, rounding.getFirst().line());
                var impact = rounding.getFirst().candidate().impact();
                assertTrue(impact.contains(new BigDecimal(0.1).setScale(2, CEILING).toPlainString()));
                assertTrue(impact.contains(new BigDecimal("0.10").toPlainString()));
            }
        }
    }

    private void checkTransaction(CodeAnalysis analysis, Side side, boolean risk, String callee, String path,
                                  String exception, String policy) {
        assertEquals(path, analysis.findDefinition(callee, side).orElseThrow().path());
        var call = analysis.findReferences(callee, side).getFirst();
        var expected = risk ? CHECKED_ROLLBACK : TRANSACTION;
        assertEquals(risk, analysis.evidence().stream().anyMatch(e -> e.side() == side && e.kind() == CHECKED_ROLLBACK));
        var evidence = analysis.evidence().stream().filter(e -> e.side() == side && e.kind() == expected
                && callee.equals(e.symbol()) && call.snippet().equals(e.snippet())).findFirst().orElseThrow();
        assertEquals(call.caller(), evidence.caller());
        assertEquals(CodeEvidence.Resolution.UNKNOWN, evidence.resolution());
        assertEquals(CodeEvidence.Reason.DYNAMIC, evidence.reason());
        assertTrue(evidence.detail().contains("受检异常 " + exception), evidence::detail);
        assertTrue(evidence.detail().contains(policy), evidence::detail);
    }

    @Test
    void computesExamplesIndependentlyOfTheReviewedFiles() {
        assertEquals("1.11", new BigDecimal(1.1).setScale(2, CEILING).toPlainString());
        assertEquals("1.10", BigDecimal.valueOf(1.1).setScale(2, CEILING).toPlainString());
        assertEquals("1.15", new BigDecimal(1.15).setScale(2, CEILING).toPlainString());
        assertEquals("1.15", BigDecimal.valueOf(1.15).setScale(2, CEILING).toPlainString());
        assertEquals("0.28", new BigDecimal(Double.parseDouble("0.29")).setScale(2, FLOOR).toPlainString());
        assertEquals("0.29", new BigDecimal("0.29").setScale(2, FLOOR).toPlainString());
    }
}
