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

    private static AssistantMessage.ToolCall read(int start, int end) {
        return tool("readFile", JSON.writeValueAsString(Map.of("path", "A.java", "side", "new",
                "start", start, "end", end)));
    }
}
