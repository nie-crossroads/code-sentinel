package io.github.codesentinel.agent;

import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.review.ReviewEngine;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.time.Duration;
import java.util.*;
import java.util.stream.IntStream;

import static io.github.codesentinel.agent.ToolSpec.JSON;
import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

class FullReviewTest {
    private static final String CODE = "class A {\n  void edit(){ mapper.update(row); }\n}\n";
    private static final String SUBMIT = """
            {"file":1,"line":2,"severity":"medium","rule":"UPDATE","title":"保存结果与实际写入不一致",
             "trigger":"已删除行","impact":"未更新仍返回成功","advice":"检查更新行数","verify":"模拟更新返回零"}
            """;
    private final List<Prompt> requests = new ArrayList<>();
    private final Map<Integer, ModelFailure> failures = new HashMap<>();
    private final List<CodeEvidence> evidence = new ArrayList<>();
    private final List<CodeAnalysis.Link> links = new ArrayList<>();
    private final Map<String, String> sources = new TreeMap<>(Map.of("A.java", CODE));

    private static AssistantMessage.ToolCall tool(String name, String args) {
        return new AssistantMessage.ToolCall("call-" + UUID.randomUUID(), "function", name, args);
    }

    private static AssistantMessage.ToolCall finish() {
        return tool("finishReview", "{\"reason\":\"本片未发现可证实的问题\"}");
    }

    private ReviewRun review(ReviewRequest.Scope scope, int rounds, AssistantMessage.ToolCall... script) {
        var changes = sources.entrySet().stream().map(e -> new Change(null, e.getKey(), Selection.INCLUDED, null,
                List.of(new Hunk(0, 0, 1, (int) e.getValue().lines().count())))).toList();
        var snapshot = new ReviewSnapshot("snap", "EMPTY_TREE", "workspace", changes, (path, side) -> {
            if (side != Side.NEW) return Optional.empty();
            if (path.equals("Other.java")) return Optional.of("class Other { int limit = 80; }");
            if (path.equals("secret/Key.java")) throw new AssertionError("读取了排除路径");
            return Optional.ofNullable(sources.get(path));
        });
        var req = new ReviewRequest(scope, null, null, false, false, Set.of(ReviewRequest.Format.JSON),
                Set.of("java"), new ReviewRequest.Budget(1, Duration.ofSeconds(30), rounds, 1_000_000));
        var model = new SpringAiGroupReviewer(p -> {
            requests.add(p);
            if (failures.containsKey(requests.size())) throw failures.get(requests.size());
            var response = AssistantMessage.builder().toolCalls(List.of(script[requests.size() - 1])).build();
            return new ChatResponse(List.of(new Generation(response)));
        });
        return new ReviewEngine(s -> new CodeAnalysis("snap", evidence, links, Map.of()), model)
                .review(new ReviewPlan(req, snapshot));
    }

    private ReviewRun full(AssistantMessage.ToolCall... calls) {
        return review(ReviewRequest.Scope.FULL, calls.length, calls);
    }

    private List<String> tools(int request) {
        return ((ToolPrompt) requests.get(request)).tools().stream().map(ToolSpec::name).toList();
    }

    @Test
    void scopesHintsAndSourcesThenRechecksEmptyAndVerifiesTheFrozenLine() {
        sources.put("B.java", "interface B { int update(); }\n");
        for (var other : List.of("B.java", "Other.java", "secret/Key.java"))
            links.add(new CodeAnalysis.Link("A.java", other, CodeAnalysis.Relation.CALL));
        evidence.add(new CodeEvidence("snap", "A.java", Side.NEW, "mapper.update(row)", "B.update()",
                CodeEvidence.Resolution.RESOLVED, CodeEvidence.Kind.IGNORED_UPDATE, 2, 2, true, "A.edit()",
                CodeEvidence.Reason.NONE, "核对影响行数"));
        var run = full(finish(), tool("submitFinding", SUBMIT), tool("resolveFinding", """
                {"decision":"confirm","assessment":"violated","reason":"未核对影响行数","next":"finish"}
                """));
        assertEquals(2, run.report().coverage().reviewed(), run.groups().toString());
        assertEquals(3, run.usage().requests());
        var payload = JSON.readTree(requests.getFirst().getUserMessage().getText());
        assertEquals(2, payload.path("targets").size());
        assertEquals("IGNORED_UPDATE", payload.at("/targets/0/hints/0/1").asString());
        assertTrue(payload.path("relatedSources").toString().contains("int limit = 80"));
        assertFalse(payload.toString().contains("secret/"));
        assertTrue(requests.get(1).getSystemMessage().getText().contains("更新命中零行"));
        assertEquals(List.of("submitFinding", "finishReview"), tools(0));
        assertEquals(List.of("resolveFinding"), tools(2));
        var finding = run.report().findings().getFirst();
        assertEquals(2, finding.line());
        assertEquals("A.java", finding.candidate().path());
        assertEquals(CODE.lines().toList().get(1), finding.evidence().snippet());
    }

    @Test
    void invalidReferenceDoesNotPublishOrLetAFailedGroupSkipItsTargets() {
        sources.put("B.java", "class B {}\n");
        links.add(new CodeAnalysis.Link("A.java", "B.java", CodeAnalysis.Relation.CALL));
        var run = full(tool("submitFinding", SUBMIT.replace("\"file\":1", "\"file\":3")),
                tool("submitFinding", SUBMIT.replace("\"line\":2", "\"line\":4")), finish(), finish());
        assertEquals(2, run.report().coverage().reviewed(), run.groups().toString());
        assertEquals(3, run.groups().size());
        assertNotNull(run.groups().getFirst().reason());
        assertEquals(4, run.usage().requests());
        assertTrue(run.report().findings().isEmpty());
        for (var turn : requests.subList(2, 4))
            assertEquals(1, JSON.readTree(turn.getUserMessage().getText()).get("targets").size());
    }

    @Test
    void allPartsMustFinishAndKeepTheirOriginalLineNumbers() {
        String text = IntStream.rangeClosed(1, 1000).mapToObj(i -> "    int value" + i + " = " + i + "; // numeric\n")
                .collect(java.util.stream.Collectors.joining());
        sources.put("A.java", text);
        var run = full(finish(), finish());
        assertEquals(1, run.report().coverage().reviewed(), run.groups().toString());
        assertEquals(2, requests.size());
        var lines = requests.stream().flatMap(t -> JSON.readTree(t.getUserMessage().getText())
                .at("/targets/0/source").asString().lines()).toList();
        assertEquals(1000, lines.size());
        var original = text.lines().toList();
        for (int i = 0; i < lines.size(); i++) assertEquals((i + 1) + "|" + original.get(i), lines.get(i));
        requests.clear();
        assertEquals(1, full(finish()).report().coverage().failed());
        assertTrue(requests.isEmpty());
        run = full(finish(), tool("submitFinding", SUBMIT), tool("submitFinding", SUBMIT));
        assertEquals(1, run.report().coverage().failed());
        assertTrue(run.report().findings().isEmpty());
        assertTrue(run.groups().getFirst().events().stream().noneMatch(e -> e.tool().equals("finishReview")));
    }

    @Test
    void packsOnlySmallUnlinkedNeighborsAndRespectsDirectoryAndFileLimits() {
        sources.clear();
        for (int i = 0; i < 5; i++) sources.put("dto/D" + i + ".java", "class D" + i + " {}");
        sources.put("dto/Large.java", "class Large {} //" + "x".repeat(2048));
        sources.put("model/M.java", "class M {}");
        var run = full(finish(), finish(), finish(), finish());
        assertEquals(7, run.report().coverage().reviewed());
        assertEquals(4, requests.size());
        assertEquals(4, JSON.readTree(requests.getFirst().getUserMessage().getText()).get("targets").size());
        for (var p : requests.subList(1, 4)) {
            var input = JSON.readTree(p.getUserMessage().getText());
            assertEquals(1, input.get("targets").size());
            assertFalse(input.has("relatedSources"));
        }
    }

    @Test
    void sameSourceRequiresFewerRequestsAndFewerSerializedBytesThanPagedReads() {
        String text = "class A {\n" + IntStream.rangeClosed(1, 130).mapToObj(i -> "  int field" + i + ";\n")
                .collect(java.util.stream.Collectors.joining()) + "  int lastField;\n}\n";
        sources.put("A.java", text);
        var old = review(ReviewRequest.Scope.WORKSPACE, 6, tool("readDiff", "{\"path\":\"A.java\"}"),
                read(13, 52), read(53, 92), read(93, 132), read(133, 133),
                tool("finishReview", "{\"snapshotId\":\"snap\"}"));
        assertEquals(1, old.report().coverage().reviewed());
        assertEquals(6, requests.size());
        var pagedPayload = JSON.readTree(OpenAiChatModel.payload(requests.getLast(), "test", true));
        assertTrue(pagedPayload.path("messages").toString().contains("lastField"));
        int paged = bytes();
        requests.clear();
        assertEquals(1, full(finish()).report().coverage().reviewed());
        assertTrue(requests.getFirst().getUserMessage().getText().contains("lastField"));
        assertEquals(1, requests.size());
        assertTrue(bytes() < paged / 2);
        System.out.printf("FULL 133 lines: paged 6 requests %d bytes, full 1 request %d bytes%n", paged, bytes());
    }

    private int bytes() {
        return requests.stream().mapToInt(p -> OpenAiChatModel.payload(p, "test", true).length).sum();
    }

    private static final String SECOND = SUBMIT.replace("\"line\":2", "\"line\":3")
            .replace("UPDATE", "DELETE").replace("已删除行", "删除不存在的行");
    private static final String CONFIRM = """
            {"assessment":"violated","decision":"confirm","reason":"未核对影响行数","next":"finish"}
            """.strip();
    private static final String BATCH = SUBMIT.strip().replace("}", ",\"additional\":[" + SECOND + "]}");
    private static final String DECIDE = CONFIRM.replace("}", """
            ,"additional":[{"id":2,"assessment":"violated","decision":"confirm","reason":"删除后仍成功"}]}
            """);

    private void sampleWithUnrelatedMethod() {
        sources.put("A.java", """
                class A {
                    void edit(){ mapper.update(row); }
                    void remove(){ mapper.delete(row); }
                    void display() {
                        // unrelated
                """ + "        render();\n".repeat(240) + "    }\n}\n");
        addFact("A.edit()", CodeEvidence.Kind.METHOD, 2, 2, "");
        addFact("A.remove()", CodeEvidence.Kind.METHOD, 3, 3, "");
        addFact("A.display()", CodeEvidence.Kind.METHOD, 4, 246, "");
    }

    private void addFact(String symbol, CodeEvidence.Kind kind, int start, int end, String detail) {
        evidence.add(new CodeEvidence("snap", "A.java", Side.NEW, "example", symbol,
                CodeEvidence.Resolution.RESOLVED, kind, start, end, true, null, CodeEvidence.Reason.NONE, detail));
    }

    @Test
    void batchPreservesBothVerifiedFindingsWithFewerCallsAndBytes() {
        sampleWithUnrelatedMethod();
        var individual = review(ReviewRequest.Scope.FULL, 8, tool("submitFinding", SUBMIT),
                tool("resolveFinding", CONFIRM.replace("finish", "continue")), tool("submitFinding", SECOND),
                tool("resolveFinding", CONFIRM.replace("未核对影响行数", "删除后仍成功")));
        assertEquals(2, individual.report().findings().size(), individual.groups().toString());
        int before = bytes();
        requests.clear();
        var batch = review(ReviewRequest.Scope.FULL, 8, tool("submitFinding", BATCH), tool("resolveFinding", DECIDE));
        assertEquals(1, batch.report().coverage().reviewed(), batch.groups().toString());
        assertEquals(individual.report().findings(), batch.report().findings());
        assertEquals(1, batch.usage().phases().get("review").requests());
        assertEquals(1, batch.usage().phases().get("verify").requests());
        assertEquals(2, requests.size());
        assertTrue(bytes() < before);
        var input = requests.getFirst().getUserMessage().getText();
        var compact = requests.getLast().getUserMessage().getText();
        assertTrue(input.contains("unrelated"));
        assertFalse(compact.contains("unrelated"));
        assertTrue(compact.contains("2|    void edit()") && compact.contains("3|    void remove()"));
        assertTrue(tools(1).contains("expandContext"));
        System.out.printf("FULL two candidates: individual 4 requests %d bytes, batch 2 requests %d bytes, "
                + "source payload %d -> %d chars%n", before, bytes(), input.length(), compact.length());
    }

    @Test
    void expansionRestoresEntireOriginalPartWithoutStartingANewBatch() {
        sampleWithUnrelatedMethod();
        var run = full(tool("submitFinding", BATCH), tool("expandContext", "{\"reason\":\"核对隐藏的保护条件\"}"),
                tool("resolveFinding", DECIDE));
        assertEquals(2, run.report().findings().size(), run.groups().toString());
        assertFalse(requests.get(1).getUserMessage().getText().contains("unrelated"));
        assertEquals(requests.getFirst().getUserMessage().getText(), requests.getLast().getUserMessage().getText());
        assertEquals(List.of("resolveFinding"), tools(2));
    }

    @Test
    void invalidBatchIsRejectedBeforeApplyingAnyDecisionAndMustBeCorrectedInFull() {
        sampleWithUnrelatedMethod();
        var invalid = full(tool("submitFinding", BATCH), tool("resolveFinding", DECIDE.replace("\"id\":2", "\"id\":1")),
                tool("resolveFinding", DECIDE.replace("删除后仍成功", "误报")));
        assertEquals(1, invalid.report().coverage().failed(), invalid.groups().toString());
        assertTrue(invalid.report().findings().isEmpty());
        requests.clear();
        var retried = full(tool("submitFinding", BATCH), tool("resolveFinding", CONFIRM),
                tool("resolveFinding", DECIDE.replace("\"violated\",\"decision\":\"confirm\",\"reason\":\"删除后仍成功\"",
                        "\"protected\",\"decision\":\"withdraw\",\"reason\":\"幂等删除已有约定\"")));
        assertEquals(1, retried.report().coverage().reviewed(), retried.groups().toString());
        assertEquals(1, retried.report().findings().size());
        assertEquals(2, retried.report().findings().getFirst().line());
    }

    @Test
    void rejectsOffPartAndNestedCandidatesAndMergesExactDuplicatesBeforeVerification() {
        var duplicate = full(tool("submitFinding", SUBMIT.strip().replace("}", ",\"additional\":[" + SUBMIT + "]}")),
                tool("resolveFinding", CONFIRM));
        assertEquals(1, duplicate.report().findings().size(), duplicate.groups().toString());
        assertTrue(duplicate.groups().toString().contains("合并重复 1 条"));
        requests.clear();
        var invalid = full(tool("submitFinding", BATCH.replace("\"line\":3", "\"line\":999")),
                tool("submitFinding", SUBMIT.strip().replace("}", ",\"additional\":[" + BATCH + "]}")));
        assertEquals(1, invalid.report().coverage().failed());
        assertTrue(invalid.report().findings().isEmpty());
        assertEquals(List.of("submitFinding"), tools(1));
    }

    @Test
    void optionalChecksReserveOneCallForEveryRemainingPart() {
        sources.put("A.java", "int id = time + random;\n" + "int padding;\n".repeat(2900));
        addFact("A.next()", CodeEvidence.Kind.ID_COLLISION, 1, 1, "同秒重复");
        var result = full(finish(), finish(), finish());
        assertEquals(1, result.report().coverage().reviewed(), result.groups().toString());
        assertEquals(3, requests.size());
        assertFalse(result.usage().phases().containsKey("recheck"));
        assertEquals(3, result.usage().phases().get("review").requests());
    }

    @Test
    void transientFailureAtLocalRoundLimitDoesNotSplitOrStopOtherGroups() {
        sources.put("B.java", "class B {}\n");
        sources.put("other/C.java", "class C {}\n");
        failures.put(1, OpenAiChatModel.httpFailure(503, "0"));
        var result = review(ReviewRequest.Scope.FULL, 1, finish(), finish());
        assertNull(result.usage().stopReason());
        assertEquals(2, result.groups().size());
        assertEquals(2, result.usage().requests());
        assertEquals(1, result.report().coverage().reviewed());
        assertEquals(2, result.report().coverage().failed());
    }

    @Test
    void newHintsReachModelAndTriggerOnlyOneOptionalTargetedRecheck() {
        addFact("A.edit()", CodeEvidence.Kind.MAPPER_SQL, 2, 2, "UPDATE 赋值列 total，未见外层 WHERE");
        addFact("A.edit()", CodeEvidence.Kind.ID_COLLISION, 2, 2, "同秒随机 ID");
        addFact("A.edit()", CodeEvidence.Kind.VALIDATION_GROUPS, 2, 2, "入口 Default");
        var run = review(ReviewRequest.Scope.FULL, 5, finish(), finish());
        assertEquals(1, run.report().coverage().reviewed());
        assertEquals(2, requests.size());
        assertEquals(1, run.usage().phases().get("recheck").requests());
        String reminder = requests.getLast().getSystemMessage().getText();
        assertTrue(reminder.contains("有限随机范围") && reminder.contains("实际写入列"));
        assertTrue(requests.getFirst().getUserMessage().getText().contains("入口 Default"));
        assertTrue(run.report().findings().isEmpty());
    }

    private static AssistantMessage.ToolCall read(int start, int end) {
        return tool("readFile", JSON.writeValueAsString(Map.of("path", "A.java", "side", "new",
                "start", start, "end", end)));
    }
}
