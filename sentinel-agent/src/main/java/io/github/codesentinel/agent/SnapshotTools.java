package io.github.codesentinel.agent;

import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.review.FileSelector;
import io.github.codesentinel.core.review.ReviewSession;
import tools.jackson.databind.JsonNode;

import java.util.*;
import java.util.stream.Stream;

import static io.github.codesentinel.core.model.ReviewSnapshot.Side;
import static io.github.codesentinel.agent.ToolSpec.JSON;

/** 不持有文件系统、Git 或终端入口。返回的正文均带快照侧和行号。 */
final class SnapshotTools {
    private final ReviewSession session;
    private final Set<String> paths = new TreeSet<>();

    SnapshotTools(ReviewSession session) {
        this.session = session;
        paths.addAll(session.group().targets());
        paths.addAll(session.group().context());
        session.snapshot().changes().forEach(c -> { if (c.oldPath() != null) paths.add(c.oldPath()); });
        paths.removeIf(p -> FileSelector.exclusion(p) != null);
    }

    String query(String tool, JsonNode args) {
        String path = args.path("path").asString("");
        if (!path.isEmpty()) {
            Checks.path(path);
            if (!paths.contains(path)) throw new IllegalArgumentException();
        }
        Side side = args.path("side").asString("").equals("old") ? Side.OLD : Side.NEW;
        String query = args.path("query").asString("");
        String symbol = args.path("symbol").asString("");
        var index = session.analysis();
        Object value = switch (tool) {
            case "readFile" -> range(path, side, args.get("start").asInt(), args.get("end").asInt());
            case "readDiff" -> diff(path, args.path("offset").asInt(0));
            case "findFiles" -> paths.stream().filter(p -> p.contains(query)).limit(20).toList();
            case "searchCode" -> search(query, side);
            case "findDefinition" -> index.findDefinition(symbol, side).stream().toList();
            case "findReferences" -> Stream.concat(index.findReferences(symbol, side).stream(),
                    index.findImplementations(symbol, side).stream()).limit(8).toList();
            case "findRelatedTests" -> index.links().stream().filter(l -> l.relation() == CodeAnalysis.Relation.TEST
                    && l.to().equals(path)).map(CodeAnalysis.Link::from).distinct().limit(10).toList();
            default -> throw new IllegalArgumentException();
        };
        var result = JSON.writeValueAsString(value);
        if (result.length() > 12_000) throw new IllegalArgumentException();
        return result.equals("[]") ? "未找到可用证据，不能据此推断不存在" : result;
    }

    private record Lines(String path, String side, int start, List<String> lines) {}

    private Lines range(String path, Side side, int start, int end) {
        if (end < start || end - start >= 40) throw new IllegalArgumentException();
        var text = session.snapshot().reader().readFile(path, side).orElseThrow();
        var lines = text.lines().skip(start - 1L).limit(end - start + 1L).toList();
        if (lines.isEmpty() || lines.stream().mapToInt(String::length).sum() > 8000) throw new IllegalArgumentException();
        return new Lines(path, side.name().toLowerCase(Locale.ROOT), start, lines);
    }

    private Object diff(String path, int offset) {
        var change = session.snapshot().changes().stream().filter(c -> c.path().equals(path)).findFirst().orElseThrow();
        var result = new ArrayList<Lines>();
        for (var h : change.hunks().stream().skip(offset).limit(3).toList()) {
            if (h.oldCount() > 0) result.add(range(change.oldPath(), Side.OLD, h.oldStart(),
                    h.oldStart() + Math.min(12, h.oldCount()) - 1));
            if (h.newCount() > 0) result.add(range(change.newPath(), Side.NEW, h.newStart(),
                    h.newStart() + Math.min(12, h.newCount()) - 1));
        }
        return Map.of("totalHunks", change.hunks().size(), "offset", offset, "first12LinesPerSide", result);
    }

    private List<Lines> search(String query, Side side) {
        var result = new ArrayList<Lines>();
        for (String path : paths) {
            var text = session.snapshot().reader().readFile(path, side).orElse("");
            var lines = text.lines().iterator();
            for (int n = 1; lines.hasNext(); n++) {
                String line = lines.next();
                if (line.length() <= 800 && line.contains(query)) {
                    result.add(new Lines(path, side.name().toLowerCase(Locale.ROOT), n, List.of(line)));
                    if (result.size() >= 10) return result;
                }
            }
        }
        return result;
    }
}
