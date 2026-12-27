package io.github.codesentinel.analysis;

import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.Kind.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class PersistenceEvidenceTest {
    private static final String MAPPER = """
            import org.apache.ibatis.annotations.Mapper;
            @Mapper interface ItemMapper {
                int updateById(long id);
            }
            """;
    private static final String EDIT = """
            class Edit {
                ItemMapper items;
                long save(long id) {
                    %s
                    return id;
                }
            }
            """;
    private static final String DELIVERY = """
            class Edit {
                String recipientEmail;
                void setAddress(String value) {}
                void persist() { setAddress(shorten(recipientEmail, 48)); }
                private static String shorten(String s, int size) {
                    if (s == null) return null;
                    %s
                }
            }
            """;
    private static final String CLEANUP = """
            import java.nio.file.*;
            import org.springframework.transaction.annotation.*;
            class Edit {
                Cleanup cleanup;
                ItemMapper items;
                @Transactional%s
                public void replace(long id, Path oldFile) throws Exception {
                    %s
                    items.updateById(id);
                }
            }
            """;

    private List<CodeEvidence> facts(String source, String... others) {
        var files = new TreeMap<String, String>();
        files.put("Edit.java", source);
        for (int i = 0; i < others.length; i++) files.put("Other" + i + ".java", others[i]);
        var change = new Change(null, "Edit.java", Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, 1, (int) source.lines().count())));
        var snapshot = new ReviewSnapshot("id", "base", "target", List.of(change), new Reader() {
            public Set<String> paths(Side side) { return side == Side.NEW ? files.keySet() : Set.of(); }
            public Optional<String> readFile(String path, Side side) { return Optional.ofNullable(files.get(path)); }
        });
        var analyzer = new JavaCodeAnalyzer();
        var analysis = analyzer.analyze(snapshot);
        assertTrue(analysis.failures().isEmpty());
        assertTrue(analysis.evidence().stream().noneMatch(e -> e.kind() == TEXT));
        assertTrue(analyzer.candidates(analysis.evidence()).isEmpty(), "线索不能自动升级为问题");
        return analysis.evidence().stream().filter(e -> e.changed() && e.path().equals("Edit.java")
                && Set.of(TRUNCATION, IGNORED_UPDATE, TX_EXTERNAL_EFFECT).contains(e.kind())).toList();
    }

    @Test
    void capturesDiscardedRowCountInsideConditionalAtCallSite() {
        var result = facts(EDIT.formatted("if (id > 0) { items.updateById(id); }"), MAPPER);
        assertEquals(1, result.size());
        var fact = result.getFirst();
        assertEquals(IGNORED_UPDATE, fact.kind());
        assertEquals(4, fact.startLine());
        assertEquals("items.updateById(id)", fact.snippet());
        assertEquals("ItemMapper.updateById(long)", fact.symbol());
        assertEquals("Edit.save(long)", fact.caller());
    }

    @Test
    void detectsExplicitMyBatisAndJdbcCounts() {
        var sql = """
                interface ItemMapper {
                    @org.apache.ibatis.annotations.Update("UPDATE item SET live=1 WHERE id=#{id}")
                    int activate(long id);
                }
                """;
        assertEquals(IGNORED_UPDATE, facts(EDIT.formatted("items.activate(id);"), sql).getFirst().kind());
        assertEquals(IGNORED_UPDATE, facts("""
                class Edit {
                    void apply(java.sql.PreparedStatement statement) throws Exception {
                        statement.executeUpdate();
                    }
                }
                """).getFirst().kind());
    }

    @Test
    void skipsConsumedResultUnknownSemanticsAndShadowAnnotation() {
        String call = EDIT.formatted("items.updateById(id);");
        assertTrue(facts(EDIT.formatted("if (items.updateById(id) == 0) throw new IllegalStateException();"), MAPPER).isEmpty());
        assertTrue(facts(EDIT.formatted("int count = items.updateById(id);"), MAPPER).isEmpty());
        assertTrue(facts(call, MAPPER.replace("int update", "void update")).isEmpty());
        assertTrue(facts(call, MAPPER.replace("org.apache.ibatis.annotations.Mapper", "local.Mapper")).isEmpty());
        assertTrue(facts(call, MAPPER.replace("annotations.Mapper;", "annotations.*; @interface Mapper {}")).isEmpty());
        assertTrue(facts(call, MAPPER.replace("int update", "@org.apache.ibatis.annotations.Select int update")).isEmpty());
    }

    @Test
    void fieldNameSelectsHelperEvidenceEvenForNeutralValueName() {
        var source = DELIVERY.replace("recipientEmail", "value").replace("setAddress", "setBillingEmail");
        var result = facts(source.formatted("return s.length() <= size ? s : s.substring(0, size);"));
        assertEquals(1, result.size());
        assertEquals("shorten(value, 48)", result.getFirst().snippet());
        assertTrue(facts(source.formatted("size++; return s.substring(0, size);")).isEmpty());
    }

    @Test
    void mapsAddressLengthFromHelperArgumentAndLiteral() {
        var result = facts(DELIVERY.formatted("return s.length() > size ? s.substring(0, size) : s;"));
        assertEquals(1, result.size());
        assertEquals(TRUNCATION, result.getFirst().kind());
        assertEquals("shorten(recipientEmail, 48)", result.getFirst().snippet());
        assertTrue(result.getFirst().detail().contains("substring(0, 48)"));
        var url = facts("""
                class Edit {
                    static String external(String url) {
                        return url.length() > 96 ? url.substring(0, 96) : url;
                    }
                }
                """);
        assertEquals("url.substring(0, 96)", url.getFirst().snippet());
    }

    @Test
    void ignoresPartialNameMatchesSanitizersAndUnrelatedArguments() {
        var limit = DELIVERY.formatted("return s.substring(0, size);");
        assertTrue(facts(limit.replace("recipientEmail", "summary")).isEmpty());
        assertTrue(facts(DELIVERY.formatted("return s.trim();")).isEmpty());
        assertTrue(facts(DELIVERY.formatted("return s.substring(1, size);")).isEmpty());
        assertTrue(facts(DELIVERY.formatted("size = s.length(); return s.substring(0, size);")).isEmpty());
        assertTrue(facts(DELIVERY.formatted("return s.substring(0, s.length());")).isEmpty());
    }

    @Test
    void tracksTransactionalDeletionThroughResolvedHelperWithTry() {
        String helper = """
                class Cleanup {
                    ObjectStorage store;
                    void remove(java.nio.file.Path path) {
                        try { store.deleteObject(path); } catch (RuntimeException ignored) {}
                    }
                }
                interface ObjectStorage { void deleteObject(java.nio.file.Path path); }
                """;
        String code = CLEANUP.formatted("", "cleanup.remove(oldFile);");
        var result = facts(code, MAPPER, helper);
        assertEquals(2, result.size());
        var fact = result.stream().filter(e -> e.kind() == TX_EXTERNAL_EFFECT).findFirst().orElseThrow();
        assertEquals("cleanup.remove(oldFile)", fact.snippet());
        assertEquals(CodeEvidence.Reason.DYNAMIC, fact.reason());
        assertTrue(facts(code, MAPPER, helper.replace("ObjectStorage", "ItemDao")).stream()
                .noneMatch(e -> e.kind() == TX_EXTERNAL_EFFECT));
    }

    @Test
    void findsDirectJdkDeletionButSkipsDeferredCallbacks() {
        var direct = facts(CLEANUP.formatted("", "Files.deleteIfExists(oldFile);"), MAPPER);
        assertTrue(direct.stream().anyMatch(e -> e.kind() == TX_EXTERNAL_EFFECT));
        String deferred = "Runnable task = () -> oldFile.toFile().delete();";
        assertTrue(facts(CLEANUP.formatted("", deferred), MAPPER).stream().noneMatch(e -> e.kind() == TX_EXTERNAL_EFFECT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"NOT_SUPPORTED", "NEVER", "SUPPORTS"})
    void doesNotAssumeAnActiveTransaction(String mode) {
        var code = CLEANUP.formatted("(propagation=Propagation." + mode + ")", "Files.delete(oldFile);");
        assertTrue(facts(code, MAPPER).stream().noneMatch(e -> e.kind() == TX_EXTERNAL_EFFECT));
    }
}
