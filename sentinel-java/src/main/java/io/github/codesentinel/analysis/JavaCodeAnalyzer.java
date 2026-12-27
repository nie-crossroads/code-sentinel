package io.github.codesentinel.analysis;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.rules.DecimalRounding;
import io.github.codesentinel.analysis.rules.ArithmeticEvidence;
import io.github.codesentinel.analysis.rules.MapperStatements;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;
import io.github.codesentinel.core.model.CodeAnalysis;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.Finding;
import io.github.codesentinel.core.model.Proposal;
import io.github.codesentinel.core.model.ReviewSnapshot;
import io.github.codesentinel.core.port.CodeAnalyzer;
import io.github.codesentinel.core.review.FileSelector;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.*;
import io.github.codesentinel.core.model.ReviewSnapshot.Change;
import io.github.codesentinel.core.model.ReviewSnapshot.Selection;
import io.github.codesentinel.core.model.ReviewSnapshot.Side;

/** 一轮分析只接受内存快照。新旧侧分别建索引，避免已删除的类型参与新侧解析。 */
public final class JavaCodeAnalyzer implements CodeAnalyzer {
    public static final String RULES_VERSION = "v16";
    private static final int MAX_FILE_CHARS = 256 * 1024;
    private static final int MAX_SIDE_CHARS = 4 * 1024 * 1024;
    private static final int MAX_FILES = 1024;

    @Override
    public Optional<Explanation> explanation(Finding finding, List<CodeEvidence> evidence) {
        return ArithmeticEvidence.explanation(finding, evidence);
    }

    @Override
    public List<Proposal> candidates(List<CodeEvidence> evidence) {
        var existing = new HashSet<String>();
        for (var e : evidence) {
            if (e.kind() == Kind.ROUNDING && e.side() == Side.OLD) existing.add(e.caller());
        }
        return evidence.stream().filter(e -> e.kind() == Kind.ROUNDING && e.side() == Side.NEW && e.changed()
                && !existing.contains(e.caller()) && e.caller() != null && e.resolution() == Resolution.RESOLVED
                && e.snippet().stripTrailing().endsWith(")") && e.endLine() - e.startLine() < 32)
                .map(DecimalRounding::proposal).toList();
    }

    @Override
    public CodeAnalysis analyze(ReviewSnapshot snapshot) {
        var evidence = new ArrayList<CodeEvidence>();
        var links = new LinkedHashSet<CodeAnalysis.Link>();
        var failures = new TreeMap<String, String>();
        for (var side : List.of(Side.NEW, Side.OLD)) {
            var targets = new TreeMap<String, Change>();
            for (var change : snapshot.changes()) {
                if (change.selection() != Selection.INCLUDED) continue;
                String path = side == Side.NEW ? change.newPath() : change.oldPath();
                if (path != null && (side == Side.NEW || change.newPath() == null
                        || change.hunks().stream().anyMatch(h -> h.oldCount() > 0))) targets.put(path, change);
            }
            if (targets.isEmpty()) continue;
            var parser = new JavaParser(new ParserConfiguration().setTabSize(1)
                    .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_25)
                    .setAttributeComments(false));
            var paths = new LinkedHashSet<>(targets.keySet());
            paths.addAll(new TreeSet<>(snapshot.reader().paths(side)));
            var files = new ArrayList<SourceUnit>();
            int remaining = MAX_SIDE_CHARS;
            for (String path : paths) {
                Change change = targets.get(path);
                if (FileSelector.exclusion(path) != null) continue;
                String source = snapshot.reader().readFile(path, side).orElse("");
                if (source.isBlank()) {
                    if (change != null) failures.put(change.path(), "缺少可分析的源码");
                    continue;
                }
                Reason reason = Reason.LIMIT;
                if (source.length() <= Math.min(remaining, MAX_FILE_CHARS) && files.size() < MAX_FILES) {
                    remaining -= source.length();
                    try {
                        var parsed = parser.parse(source);
                        if (parsed.isSuccessful() && parsed.getResult().isPresent()) {
                            files.add(new SourceUnit(snapshot.id(), path, side, source, parsed.getResult().get(),
                                    change == null ? List.of() : change.hunks()));
                            continue;
                        }
                        reason = Reason.SYNTAX;
                    } catch (RuntimeException | StackOverflowError ignored) {
                        reason = Reason.SYNTAX;
                    }
                }
                if (change != null) fallback(snapshot.id(), path, side, source, change, reason, evidence, failures);
            }
            var index = new SnapshotSymbols(files);
            var collector = new EvidenceCollector(index, links,
                    new MapperStatements(side == Side.NEW ? snapshot.reader().mapperXml() : Map.of()));
            for (var file : files) {
                var change = targets.get(file.path());
                try {
                    var items = collector.scan(file);
                    evidence.addAll(items);
                    if (change != null && (items.isEmpty() || !change.hunks().isEmpty()
                            && items.stream().noneMatch(e -> e.changed() && e.path().equals(file.path())))) {
                        fallback(snapshot.id(), file.path(), side, snapshot.reader().readFile(file.path(), side).orElseThrow(),
                                change, Reason.UNRESOLVED, evidence, failures);
                    }
                } catch (RuntimeException | StackOverflowError unavailable) {
                    if (change != null) fallback(snapshot.id(), file.path(), side,
                            snapshot.reader().readFile(file.path(), side).orElseThrow(),
                            change, Reason.UNRESOLVED, evidence, failures);
                }
            }
        }
        return new CodeAnalysis(snapshot.id(), evidence, List.copyOf(links), failures);
    }

    // 只截取有限行的原始文本，不用正则猜测方法、注解或调用目标。
    private static void fallback(String id, String path, Side side, String source, Change change, Reason reason,
                                 List<CodeEvidence> evidence, Map<String, String> failures) {
        String detail = switch (reason) {
            case SYNTAX -> "语法错误或不支持的语法";
            case LIMIT -> "超过语法分析预算";
            default -> "变更未能映射到声明";
        };
        int count = 0;
        int line = 0;
        var lines = source.lines().iterator();
        while (lines.hasNext() && count < 8) {
            String text = lines.next();
            line++;
            if (text.isBlank() || text.codePoints().noneMatch(Character::isJavaIdentifierStart)) continue;
            final int current = line;
            boolean changed = change.hunks().stream().anyMatch(h -> side == Side.NEW
                    ? current >= h.newStart() && current < h.newStart() + h.newCount()
                    : current >= h.oldStart() && current < h.oldStart() + h.oldCount());
            if (!changed && !change.hunks().isEmpty()) continue;
            evidence.add(new CodeEvidence(id, path, side, text.substring(0, Math.min(240, text.length())),
                    null, Resolution.UNKNOWN, Kind.TEXT, line, line, changed, null, reason, detail + "，仅保留文本"));
            count++;
        }
        if (count == 0 && (reason != Reason.UNRESOLVED || evidence.stream().noneMatch(e -> e.path().equals(path)
                && e.side() == side))) failures.put(change.path(), detail + "，无可用文本证据");
    }
}
