package io.github.codesentinel.agent;

import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;
import io.github.codesentinel.core.review.FileSelector;
import io.github.codesentinel.core.review.ReviewSession;

import java.util.*;

import static io.github.codesentinel.core.model.ReviewSnapshot.Side.NEW;

/** 一个对话只看一个有界分片。文件和行引用只能落在本片实际发送的目标上。 */
record FullReviewPart(List<Source> targets) {
    private static final int TARGET_CHARS = 24 * 1024;
    private static final int CONTEXT_CHARS = 4 * 1024;

    record Source(String path, int first, List<String> lines, int total) {
        boolean contains(int line) { return line >= first && line - first < lines.size(); }

        String numbered() {
            var out = new StringBuilder();
            for (int i = 0; i < lines.size(); i++) {
                out.append(i + first).append('|').append(lines.get(i)).append('\n');
            }
            return out.toString();
        }
    }

    static List<FullReviewPart> split(ReviewSession session) {
        var parts = new ArrayList<FullReviewPart>();
        var batch = new ArrayList<Source>();
        int used = 0;
        for (var change : session.snapshot().changes()) {
            String path = change.path();
            if (FileSelector.exclusion(path) != null || change.kind() != ReviewSnapshot.Kind.ADDED
                    || change.selection() != ReviewSnapshot.Selection.INCLUDED || change.hunks().size() != 1)
                throw new IllegalArgumentException("全量目标不完整");
            var lines = session.snapshot().reader().readFile(path, NEW).orElseThrow().lines().toList();
            var hunk = change.hunks().getFirst();
            if (hunk.oldCount() != 0 || hunk.newStart() != 1 || hunk.newCount() != lines.size() || lines.isEmpty())
                throw new IllegalArgumentException("全量目标行范围不一致");
            var starts = new TreeSet<Integer>();
            for (var e : session.analysis().evidence()) {
                if (e.path().equals(path) && e.side() == NEW && e.kind() == CodeEvidence.Kind.METHOD)
                    starts.add(e.startLine() - 1);
            }
            int first = 0;
            while (first < lines.size()) {
                int end = first, size = 0;
                while (end < lines.size()) {
                    int next = lines.get(end).length() + 8;
                    if (size + next > TARGET_CHARS) break;
                    size += next;
                    end++;
                }
                if (end == first) throw new IllegalArgumentException("单行超出全量分片上限");
                if (used + size > TARGET_CHARS) {
                    parts.add(new FullReviewPart(List.copyOf(batch)));
                    batch.clear();
                    used = 0;
                }
                // 优先在方法间切分。超大方法仍按整行切分，绝不截去尾部。
                if (end < lines.size()) {
                    Integer boundary = starts.floor(end);
                    if (boundary != null && boundary > first + (end - first) / 2) end = boundary;
                }
                batch.add(new Source(path, first + 1, lines.subList(first, end), lines.size()));
                used += size;
                first = end;
            }
        }
        if (!batch.isEmpty()) parts.add(new FullReviewPart(List.copyOf(batch)));
        return parts;
    }

    Source target(int file, int line) {
        if (file < 1 || file > targets.size()) throw new IllegalArgumentException("目标编号无效");
        var target = targets.get(file - 1);
        if (!target.contains(line) || target.lines().get(line - target.first()).isBlank())
            throw new IllegalArgumentException("行不在本片目标内");
        return target;
    }

    List<CodeEvidence> hints(ReviewSession session) {
        // 逐文件轮流取证，避免一个长文件占满全组线索。
        var queues = new ArrayList<Deque<CodeEvidence>>();
        for (var target : targets) {
            var queue = new ArrayDeque<CodeEvidence>();
            session.analysis().evidence().stream()
                    .filter(e -> e.side() == NEW && e.path().equals(target.path()) && target.contains(e.startLine()))
                    .filter(e -> SpringAiGroupReviewer.priority(e) < 2 || e.kind() == CodeEvidence.Kind.AMOUNT)
                    .sorted(Comparator.comparingInt(SpringAiGroupReviewer::priority))
                    .limit(16).forEach(queue::add);
            queues.add(queue);
        }
        var selected = new ArrayList<CodeEvidence>();
        while (selected.size() < 24 && !queues.isEmpty()) {
            queues.removeIf(Deque::isEmpty);
            for (var q : queues) if (selected.size() < 24) selected.add(q.remove());
        }
        return selected;
    }

    String input(ReviewSession session, List<CodeEvidence> hints) {
        return input(session, hints, List.of());
    }

    String input(ReviewSession session, List<CodeEvidence> hints, List<CandidateReview> reviews) {
        var sources = new ArrayList<Object>();
        var retained = relatedMethods(session, reviews);
        for (var source : targets) {
            var facts = hints.stream().filter(e -> e.path().equals(source.path()) && source.contains(e.startLine()))
                    .map(e -> List.of(e.startLine(), e.kind(), e.reason(), e.detail().length() > 160 ? "" : e.detail()))
                    .toList();
            var entry = new LinkedHashMap<String, Object>();
            entry.put("file", sources.size() + 1);
            entry.put("path", source.path());
            entry.put("totalLines", source.total());
            entry.put("source", reviews.isEmpty() ? source.numbered()
                    : excerpts(source, session, hints, reviews, retained));
            if (!facts.isEmpty()) entry.put("hints", facts);
            sources.add(entry);
        }
        var payload = new LinkedHashMap<String, Object>();
        payload.put("targets", sources);
        payload.put("rules", new TreeSet<>(session.group().rules()));
        var related = related(session);
        if (!related.isEmpty()) payload.put("relatedSources", related);
        return ToolSpec.JSON.writeValueAsString(payload);
    }

    // 仅复核时省略无关方法体。保留候选所在方法、直接调用方和被调用方，完整保留关联源码与线索。
    private static Set<String> relatedMethods(ReviewSession session, List<CandidateReview> reviews) {
        if (reviews.isEmpty()) return Set.of();
        var roots = new HashSet<String>();
        var evidence = session.analysis().evidence();
        for (var e : evidence) {
            if (e.side() != NEW || e.kind() != CodeEvidence.Kind.METHOD || e.symbol() == null) continue;
            for (var review : reviews) {
                var p = review.proposal();
                if (p.candidate().path().equals(e.path()) && p.line() >= e.startLine() && p.line() <= e.endLine())
                    roots.add(e.symbol());
            }
        }
        var retained = new HashSet<>(roots);
        for (var e : evidence) {
            if (e.side() != NEW || e.kind() != CodeEvidence.Kind.CALL || e.caller() == null || e.symbol() == null)
                continue;
            if (roots.contains(e.caller())) retained.add(e.symbol());
            if (roots.contains(e.symbol())) retained.add(e.caller());
        }
        return retained;
    }

    private static String excerpts(Source source, ReviewSession session, List<CodeEvidence> hints,
                                   List<CandidateReview> reviews, Set<String> retained) {
        if (retained.isEmpty()) return source.numbered();
        var omit = new BitSet();
        var keep = new BitSet();
        for (var e : session.analysis().evidence()) {
            if (e.side() != NEW || !source.path().equals(e.path()) || e.kind() != CodeEvidence.Kind.METHOD
                    || e.endLine() < source.first() || e.startLine() > source.first() + source.lines().size() - 1)
                continue;
            int start = Math.max(e.startLine(), source.first());
            int end = Math.min(e.endLine(), source.first() + source.lines().size() - 1);
            if (e.symbol() == null || retained.contains(e.symbol()) || start != e.startLine() || end != e.endLine())
                keep.set(start, end + 1);
            else if (end - start > 3) omit.set(start + 1, end);
        }
        for (var review : reviews) {
            var p = review.proposal();
            if (source.path().equals(p.candidate().path())) keep.set(p.line());
        }
        for (var hint : hints) if (source.path().equals(hint.path())) keep.set(hint.startLine());
        omit.andNot(keep);
        var out = new StringBuilder();
        for (int i = 0; i < source.lines().size(); i++) {
            int line = source.first() + i;
            if (!omit.get(line)) out.append(line).append('|').append(source.lines().get(i)).append('\n');
            else if (!omit.get(line - 1)) out.append("…省略方法体…\n");
        }
        return out.toString();
    }

    // 优先给出实际被调方法。只取授权上下文内能完整放下的方法或小文件。
    private Map<String, String> related(ReviewSession session) {
        var calls = new HashSet<String>();
        var evidence = session.analysis().evidence();
        for (var e : evidence) {
            if (e.kind() == CodeEvidence.Kind.CALL && e.side() == NEW && e.symbol() != null
                    && targets.stream().anyMatch(t -> t.path().equals(e.path()) && t.contains(e.startLine())))
                calls.add(e.symbol());
        }
        var paths = new TreeSet<>(session.group().context());
        paths.removeIf(p -> FileSelector.exclusion(p) != null);
        var methods = evidence.stream().filter(e -> e.kind() == CodeEvidence.Kind.METHOD && e.side() == NEW
                && paths.contains(e.path()) && calls.contains(e.symbol()) && e.resolution() == CodeEvidence.Resolution.RESOLVED)
                .sorted(Comparator.comparing(CodeEvidence::path).thenComparingInt(CodeEvidence::startLine)).toList();
        var result = new LinkedHashMap<String, String>();
        int left = CONTEXT_CHARS;
        var byPath = new HashMap<String, List<String>>();
        for (var method : methods) {
            var lines = byPath.computeIfAbsent(method.path(), p -> session.snapshot().reader().readFile(p, NEW)
                    .orElse("").lines().toList());
            if (method.endLine() > lines.size() || method.endLine() - method.startLine() > 100) continue;
            var text = String.join("\n", lines.subList(method.startLine() - 1, method.endLine()));
            if (text.length() + method.path().length() > left) continue;
            result.merge(method.path(), text, (a, b) -> a + "\n…\n" + b);
            left -= text.length() + method.path().length();
        }
        for (var path : paths) {
            if (left <= 0 || result.size() >= 6) break;
            if (result.containsKey(path)) continue;
            String text = session.snapshot().reader().readFile(path, NEW).orElse("");
            if (text.isBlank() || text.length() + path.length() > left) continue;
            result.put(path, text);
            left -= text.length() + path.length();
        }
        return result;
    }
}
