package io.github.codesentinel.report;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static io.github.codesentinel.core.model.ReviewRequest.Format.*;
import static io.github.codesentinel.report.JsonWriter.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class ReportStoreTest {
    @TempDir Path repo;

    private ReportDocument fresh() throws Exception {
        var template = OrderExample.sample();
        var json = new JsonWriter().render(template).replace(template.runId(), UUID.randomUUID().toString());
        return MAPPER.readValue(json, ReportDocument.class);
    }

    @Test
    void a08AllWritersShareOrderExample() throws Exception {
        var example = fresh();
        assertEquals(0, example.usage().priorRequests());
        assertEquals(0, example.usage().reusedGroups());
        assertEquals(example.usage().knownTokens(), example.usage().chargedTokens());
        assertTrue(example.usage().phases().isEmpty());
        var json = new JsonWriter().render(example);
        var html = new HtmlWriter();
        assertEquals(MAPPER.readTree(json), MAPPER.readTree(html.extract(html.render(json))));
        var console = new ConsoleWriter().render(example);
        assertTrue(console.contains("已审 8/8"));
        assertTrue(console.contains("高风险 1  中风险 2  低风险 1"));
        assertTrue(console.contains("complete / hold"));
        assertEquals(4, example.findings().size());
        for (var issue : example.findings()) {
            assertTrue(console.contains(issue.path() + ":" + issue.line()));
            assertTrue(console.contains(issue.title()));
        }
    }

    @Test
    void a09FailedPublishKeepsLastValidRunAndJsonDoesNotOpenOldHtml() throws Exception {
        var store = new ReportStore(repo);
        assertTrue(store.list().isEmpty());
        assertFalse(Files.exists(repo.resolve(".codesentinel")));
        var first = fresh();
        var dir = store.save(first, Set.of(JSON, HTML));
        var latest = dir.getParent().getParent();
        Files.delete(latest.resolve("latest.html"));
        Files.createDirectory(latest.resolve("latest.html"));
        var second = fresh();
        assertThrows(IOException.class, () -> store.save(second, Set.of(JSON, HTML)));
        assertEquals(dir.resolve("report.html"), store.latestHtml());
        assertEquals(1, store.list().size());
        assertEquals(new JsonWriter().render(first), Files.readString(latest.resolve("latest.json")));
        Files.delete(latest.resolve("latest.html"));
        var third = fresh();
        store.save(third, Set.of(JSON));
        assertTrue(assertThrows(IOException.class, store::latestHtml).getMessage().contains("HTML 不存在"));
        assertEquals(2, store.list().size());
        assertTrue(Files.exists(dir.resolve("report.html")));
        assertThrows(IOException.class, () -> store.save(first, Set.of(JSON)));
    }

    @Test
    void concurrentPublishKeepsAliasesConsistent() throws Exception {
        var store = new ReportStore(repo);
        Callable<Path> save = () -> {
            var report = fresh();
            return store.save(report, Set.of(JSON, HTML));
        };
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (var future : pool.invokeAll(List.of(save,save,save,save))) assertNotNull(future.get());
        }
        assertEquals(4, store.list().size());
        var dir = store.latestHtml().getParent();
        for (var ext : List.of("json","html")) {
            assertEquals(-1, Files.mismatch(dir.resolve("report." + ext),dir.getParent().getParent().resolve("latest." + ext)));
        }
    }

    @Test
    void rejectsTraversalTamperingAndUnknownProtocol() throws Exception {
        var store = new ReportStore(repo);
        var report = fresh();
        var dir = store.save(report, Set.of(HTML));
        var file = store.latestHtml();
        Files.writeString(file, "<script>alert(1)</script>" + Files.readString(file));
        assertThrows(IOException.class, store::latestHtml);
        var meta = dir.resolve("run.json");
        Files.writeString(meta, Files.readString(meta).replace("\"1.0\"", "\"2.0\""));
        assertThrows(IOException.class, store::list);
        Files.writeString(dir.getParent().getParent().resolve("latest.run"), "../../src");
        assertThrows(IOException.class, store::latestHtml);
    }

    @Test
    void r02UntrustedContentCannotBreakTheDataContainer() throws Exception {
        var raw = "中文 \"></script><img src=x onerror=alert(1)> & '";
        var json = MAPPER.writeValueAsString(List.of(raw));
        var writer = new HtmlWriter();
        String html = writer.render(json);
        assertFalse(html.contains("<img src=x"));
        assertEquals(raw, MAPPER.readTree(writer.extract(html)).get(0).asString());
        assertFalse(ConsoleWriter.display("A\nB\u001b").contains("\n"));
        assertFalse(ConsoleWriter.display("A\nB\u001b").contains("\u001b"));
    }
}
