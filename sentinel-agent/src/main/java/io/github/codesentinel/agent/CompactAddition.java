package io.github.codesentinel.agent;

import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;
import io.github.codesentinel.core.review.FileSelector;
import io.github.codesentinel.core.review.ReviewSession;

import java.util.*;

/** 单个完整新增目标可带少量只读关联源码。行号始终只能引用目标。 */
record CompactAddition(String path, List<String> lines, Map<String, String> related, boolean repeated) {
    static Optional<CompactAddition> from(ReviewSession session) {
        var snapshot = session.snapshot();
        if (snapshot.changes().size() != 1 || session.group().context().size() > 3) return Optional.empty();
        var change = snapshot.changes().getFirst();
        if (change.kind() != ReviewSnapshot.Kind.ADDED || change.hunks().size() != 1
                || FileSelector.exclusion(change.path()) != null || session.analysis().evidence().stream()
                .filter(e -> e.path().equals(change.path())).limit(41).count() > 40) return Optional.empty();
        var hunk = change.hunks().getFirst();
        if (hunk.oldCount() != 0 || hunk.newStart() != 1 || hunk.newCount() > 40) return Optional.empty();
        var text = snapshot.reader().readFile(change.path(), ReviewSnapshot.Side.NEW).orElse("");
        if (text.isBlank() || text.length() > 8192) return Optional.empty();
        var lines = text.lines().toList();
        if (hunk.newCount() != lines.size()) return Optional.empty();
        var seen = new HashSet<String>();
        boolean repeated = false;
        for (var line : lines) {
            if (line.length() > 2048) return Optional.empty();
            // 重复行不影响通读。是否可发布行级发现仍由 EvidenceVerifier 匹配整个变更决定。
            if (line.chars().anyMatch(Character::isJavaIdentifierPart) && !seen.add(line.strip())) repeated = true;
        }
        var related = new TreeMap<String, String>();
        int remaining = 8192 - text.length();
        for (String path : session.group().context()) {
            // 无可解析的新侧类型、越界或不完整时保留原有按需取证权限。
            if (FileSelector.exclusion(path) != null || session.analysis().evidence().stream().noneMatch(e ->
                    e.path().equals(path) && e.side() == ReviewSnapshot.Side.NEW && e.kind() == CodeEvidence.Kind.TYPE
                    && e.resolution() == CodeEvidence.Resolution.RESOLVED)) return Optional.empty();
            String source = snapshot.reader().readFile(path, ReviewSnapshot.Side.NEW).orElse("");
            if (source.isBlank() || source.length() > remaining || source.lines().limit(41).count() > 40
                    || source.lines().anyMatch(line -> line.length() > 2048)) return Optional.empty();
            remaining -= source.length();
            related.put(path, source);
        }
        return Optional.of(new CompactAddition(change.path(), lines, Collections.unmodifiableMap(related), repeated));
    }

    Map<Integer, String> numberedLines() {
        var numbered = new LinkedHashMap<Integer, String>();
        for (int i = 0; i < lines.size(); i++) numbered.put(i + 1, lines.get(i));
        return numbered;
    }

    String snippet(int line, String rule, List<CodeEvidence> evidence) {
        if (line < 1 || line > lines.size() || lines.get(line - 1).isBlank())
            throw new IllegalArgumentException("无效行引用");
        return snippet(path, lines.get(line - 1), line, rule, evidence);
    }

    static String snippet(String path, String raw, int line, String rule, List<CodeEvidence> evidence) {
        var original = raw.strip();
        if (rule.equals("CS-JAVA-001")) {
            // 沿用金额规则的 AST 引文及指纹，不把同一行的多个表达式猜成一个。
            var amounts = evidence.stream().filter(e -> e.kind() == CodeEvidence.Kind.AMOUNT
                    && e.path().equals(path) && e.side() == ReviewSnapshot.Side.NEW && e.startLine() == line
                    && e.endLine() == line && original.contains(e.snippet())).toList();
            if (amounts.size() == 1) return amounts.getFirst().snippet();
        }
        return original;
    }
}
