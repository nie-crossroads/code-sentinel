package io.github.codesentinel.analysis;

import io.github.codesentinel.core.model.CodeAnalysis;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.Kind.*;
import static io.github.codesentinel.core.model.CodeEvidence.Reason.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class CrossFileEvidenceTest {
    private static final String DECLARATION = "package example; public interface ItemMapper { int apply(long id); }";
    private static final String MAPPER = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="example.ItemMapper">
                <update id="apply">%s</update>
            </mapper>
            """;

    private CodeAnalysis analyze(Map<String, String> java, Map<String, String> xml) {
        var changes = java.entrySet().stream().map(entry -> new Change(null, entry.getKey(), Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, 1, (int) entry.getValue().lines().count())))).toList();
        var snapshot = new ReviewSnapshot("id", "base", "workspace", changes, new Reader() {
            public Optional<String> readFile(String path, Side side) { return Optional.ofNullable(java.get(path)); }
            public Map<String, String> mapperXml() { return xml; }
        });
        var analyzer = new JavaCodeAnalyzer();
        var analysis = analyzer.analyze(snapshot);
        assertTrue(analysis.failures().isEmpty());
        assertTrue(analysis.evidence().stream().noneMatch(e -> e.kind() == TEXT));
        assertTrue(analyzer.candidates(analysis.evidence()).isEmpty());
        return analysis;
    }

    private List<CodeEvidence> mapperHints(String source, Map<String, String> xml) {
        return analyze(Map.of("ItemMapper.java", source), xml).evidence().stream()
                .filter(e -> e.kind() == MAPPER_SQL).toList();
    }

    @Test
    void b04UsesQualifiedNamespaceAndProjectsOnlyStructureToCallerAndDeclaration() {
        String other = MAPPER.formatted("UPDATE ignored SET unrelated=1").replace("example.", "other.");
        String sql = "UPDATE private_table SET handle=#{value}, visible='private literal, WHERE' WHERE id=#{id}";
        var result = analyze(Map.of(
                "ItemMapper.java", DECLARATION,
                "other/ItemMapper.java", DECLARATION.replace("package example;", "package other;"),
                "Service.java", """
                    package example;
                    class Service {
                        ItemMapper mapper;
                        int read(long id) { return mapper.apply(id); }
                    }
                    """), Map.of("mapper/a.xml", MAPPER.formatted(sql), "OtherMapper.xml", other));
        var facts = result.evidence().stream().filter(e -> e.kind() == MAPPER_SQL).toList();
        assertEquals(3, facts.size());
        for (var fact : facts) {
            assertEquals(NONE, fact.reason());
            assertEquals(fact.path().equals("other/ItemMapper.java")
                    ? "UPDATE 赋值列 unrelated，未见外层 WHERE，核对影响范围及读取入口"
                    : "UPDATE 赋值列 handle,visible，有外层 WHERE", fact.detail());
            assertFalse(fact.snippet().contains("private"));
        }
        var call = facts.stream().filter(e -> e.path().equals("Service.java")).findFirst().orElseThrow();
        assertEquals("mapper.apply(id)", call.snippet());
        assertEquals(4, call.startLine());
        assertEquals("example.ItemMapper.apply(long)", call.symbol());
    }

    @Test
    void onlyOuterWhereRestrictsUpdate() {
        String update = "UPDATE items i SET i.total=(SELECT count(*) FROM records r WHERE i.id=r.id)";
        var facts = mapperHints(DECLARATION, Map.of("mappers/Item.xml", "\uFEFF" + MAPPER.formatted(update)));
        assertEquals(1, facts.size());
        assertEquals("UPDATE 赋值列 total，未见外层 WHERE，核对影响范围及读取入口", facts.getFirst().detail());
    }

    @ParameterizedTest
    @ValueSource(strings = {"UPDATE items SET active=1 <where>id=#{id}</where>",
            "UPDATE items SET name=${name}", "<include refid='body'/>",
            "UPDATE items SET x=1; DELETE FROM records", "UPDATE items SET flag='unterminated"})
    void b04DynamicOrUnsupportedStatementsStayUnknown(String body) {
        var hints = mapperHints(DECLARATION, Map.of("ItemMapper.xml", MAPPER.formatted(body)));
        assertEquals(1, hints.size());
        assertEquals(DYNAMIC, hints.getFirst().reason());
        assertFalse(hints.getFirst().detail().contains("WHERE"));
    }

    @Test
    void b04AmbiguityDoesNotBindAcrossOverloadsOrDuplicateMappings() {
        String xml = MAPPER.formatted("UPDATE items SET flag=1");
        var multiple = mapperHints(DECLARATION, Map.of("a/ItemMapper.xml", xml, "b/ItemMapper.xml", xml));
        assertEquals(AMBIGUOUS, multiple.getFirst().reason());
        var overloaded = mapperHints(DECLARATION.replace(" }", " int apply(); }"), Map.of("ItemMapper.xml", xml));
        assertEquals(2, overloaded.size());
        assertTrue(overloaded.stream().allMatch(e -> e.reason() == AMBIGUOUS));
    }

    @Test
    void rejectsEntitiesMalformedXmlAndUnrelatedResources() {
        String xml = MAPPER.formatted("UPDATE items SET val=2");
        String entity = """
                <!DOCTYPE mapper [<!ENTITY sample SYSTEM "file:///no-such-resource">]>
                <mapper namespace="example.ItemMapper"><update id="apply">UPDATE a SET flag=&sample;</update></mapper>
                """;
        assertTrue(mapperHints(DECLARATION, Map.of("ItemMapper.xml", entity)).isEmpty());
        assertTrue(mapperHints(DECLARATION, Map.of("ItemMapper.xml", xml + "<broken>")).isEmpty());
        assertTrue(mapperHints(DECLARATION, Map.of("secrets/ItemMapper.xml", xml, "pom.xml", xml)).isEmpty());
        assertTrue(mapperHints(DECLARATION, Map.of("OtherMapper.xml", xml.replace("example.", "other."))).isEmpty());
    }

    private List<CodeEvidence> counterHints(String entry, String reference) {
        String service = """
                package demo;
                class Desk {
                    JobMapper jobs;
                    other.JobMapper other;
                    TotalMapper totals;
                    void approve(long id) { %s }
                    void edit(long id) { %s }
                    void compensate(long id) { totals.incrementOpen(id); }
                }
                interface JobMapper {
                    void updateState(long id, int state);
                    void updateState(long id, String state);
                }
                interface TotalMapper { void incrementOpen(long id); }
                """.formatted(reference, entry);
        var result = analyze(Map.of("Desk.java", service, "other/JobMapper.java",
                "package other; public interface JobMapper { void updateState(long id, int state); }"), Map.of());
        return result.evidence().stream().filter(e -> e.kind() == COUNTER_SYNC).toList();
    }

    private static final String WITH_COUNT = "jobs.updateState(id, 1); if (id > 0) totals.incrementOpen(id);";

    @Test void unresolvedReferenceCanOnlySuggestAnUnambiguousReceiver() {
        var source = """
                package demo;
                class Desk {
                    JobMapper jobs;
                    TotalMapper totals;
                    void approve(Missing input) {
                        jobs.updateState(input.getId(), 1);
                        totals.incrementOpen(input.getId());
                    }
                    void edit(long id) { jobs.updateState(id, 0); }
                }
                interface JobMapper { void updateState(long id, int value); }
                interface TotalMapper { void incrementOpen(long id); }
                """;
        var hints = analyze(Map.of("Desk.java", source), Map.of()).evidence().stream()
                .filter(e -> e.kind() == COUNTER_SYNC).toList();
        assertEquals(1, hints.size());
        assertEquals(CodeEvidence.Reason.UNRESOLVED, hints.getFirst().reason());
        assertTrue(hints.getFirst().caller().contains(".edit("));
        assertTrue(counterHints("jobs.updateState(id, 0);",
                "jobs.updateState(missing(), 1); totals.incrementOpen(id);").isEmpty());
    }

    @Test
    void directsCounterCheckToTheSingleUpdateEntryOnly() {
        var result = counterHints("jobs.updateState(id, 0);", WITH_COUNT);
        assertEquals(1, result.size());
        var hint = result.getFirst();
        assertEquals("demo.JobMapper.updateState(long, int)", hint.symbol());
        assertEquals("demo.Desk.edit(long)", hint.caller());
        assertEquals("jobs.updateState(id, 0)", hint.snippet());
        assertTrue(hint.detail().contains("approve") && hint.detail().contains("incrementOpen"));
        assertTrue(hint.detail().contains("补偿"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"other.updateState(id, 0);", "jobs.updateState(id, \"held\");",
            "jobs.updateState(id, 0); totals.incrementOpen(id);", "jobs.updateState(id, 0); compensate(id);",
            "if (id > 0) jobs.updateState(id, 0);", "jobs.updateState(id, missing());"})
    void counterComparisonExcludesOtherNamespacesOverloadsCompensationAndAmbiguity(String entry) {
        assertTrue(counterHints(entry, WITH_COUNT).isEmpty());
    }

    @Test
    void separateOrDeferredCounterAdjustmentIsNotAReferencePath() {
        assertTrue(counterHints("jobs.updateState(id, 0);", "jobs.updateState(id, 1);").isEmpty());
        assertTrue(counterHints("jobs.updateState(id, 0);",
                "jobs.updateState(id, 1); Runnable retry = () -> totals.incrementOpen(id);").isEmpty());
    }

    private List<CodeEvidence> idHints(String body) {
        String source = """
                import java.time.*;
                import java.time.format.DateTimeFormatter;
                import java.util.concurrent.ThreadLocalRandom;

                class IdFactory {
                    static final DateTimeFormatter SECOND = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
                    String nextId() {
                        %s
                    }
                }
                """.formatted(body);
        return analyze(Map.of("IdFactory.java", source), Map.of()).evidence().stream()
                .filter(e -> e.kind() == ID_COLLISION).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Instant.now().getEpochSecond()", "System.currentTimeMillis() / 1_000L",
            "SECOND.format(LocalDateTime.now())", "LocalDateTime.now().format(SECOND)"})
    void detectsBoundedSuffixOnSameSecondSource(String prefix) {
        var hints = idHints("""
                var timestamp = %s;
                int suffix = ThreadLocalRandom.current().nextInt(10, 100);
                return timestamp + "-" + suffix;
                """.formatted(prefix));
        assertEquals(1, hints.size());
        assertEquals("ThreadLocalRandom.current().nextInt(10, 100)", hints.getFirst().snippet());
    }

    @ParameterizedTest
    @ValueSource(strings = {"int n=ThreadLocalRandom.current().nextInt(7); return Long.toString(Instant.now().getEpochSecond());",
            "return System.nanoTime() + \":\" + ThreadLocalRandom.current().nextInt(7);",
            "return Instant.now().getEpochSecond() + \":\" + java.util.UUID.randomUUID();",
            "return LocalDateTime.now().format(DateTimeFormatter.ofPattern(\"ss.SSS\")) + ThreadLocalRandom.current().nextInt(7);"})
    void noPairForUnrelatedRandomValueOrDifferentPrecision(String body) {
        assertTrue(idHints(body).isEmpty());
    }

    @Test
    void unresolvedParameterDoesNotAcquireAnUnrelatedDtoOrHideDependencyFailures() {
        String controller = """
                package demo;
                import org.springframework.validation.annotation.Validated;
                class Endpoint {
                    void create(@Validated UnknownRequest request) {}
                }
                """;
        var result = analyze(Map.of("Endpoint.java", controller,
                "Other.java", "package other; public class UnknownRequest {}"), Map.of());
        assertTrue(result.evidence().stream().noneMatch(e -> e.kind() == VALIDATION_GROUPS));
        assertTrue(result.evidence().stream().anyMatch(e -> e.kind() == ANNOTATION && e.reason() == UNRESOLVED));
        assertTrue(result.evidence().stream().anyMatch(e -> e.kind() == TYPE && e.reason() == MISSING_DEPENDENCY));
    }

    @Test
    void preservesControllerGroupsOnDtoAndResolvesFieldAndParameterAnnotationOwners() {
        String dto = "package demo; public class Order { @NotEmpty String title; }";
        String controller = """
                package demo;
                import org.springframework.validation.annotation.Validated;
                class Endpoint {
                    void create(@Validated({Default.class, PublicForm.class}) Order item) {}
                }
                """;
        var result = analyze(Map.of("Order.java", dto, "Endpoint.java", controller), Map.of());
        var groups = result.evidence().stream().filter(e -> e.kind() == VALIDATION_GROUPS).toList();
        assertEquals(2, groups.size());
        assertTrue(groups.stream().allMatch(e -> e.detail().contains("Default,PublicForm")));
        assertTrue(groups.stream().anyMatch(e -> e.path().equals("Order.java") && e.snippet().equals("Order")));
        assertTrue(result.evidence().stream().filter(e -> e.kind() == ANNOTATION).allMatch(e -> e.reason() == NONE));
        assertTrue(result.links().contains(new CodeAnalysis.Link("Endpoint.java", "Order.java", CodeAnalysis.Relation.CALL)));
        var unrelated = analyze(Map.of("Order.java", dto, "Endpoint.java", controller.replace(
                "org.springframework.validation.annotation", "another")), Map.of());
        assertTrue(unrelated.evidence().stream().noneMatch(e -> e.kind() == VALIDATION_GROUPS));
    }
}
