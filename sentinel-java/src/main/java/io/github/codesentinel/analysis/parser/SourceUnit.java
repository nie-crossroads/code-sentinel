package io.github.codesentinel.analysis.parser;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot;

import java.util.List;

import static io.github.codesentinel.core.model.CodeEvidence.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.Side;

/** 行号取自解析器，原文直接从当前侧快照截取，避免格式化改变缩进、换行或注释。 */
public final class SourceUnit {
    private final String snapshotId;
    private final String path;
    private final Side side;
    private final String source;
    private final CompilationUnit tree;
    private final List<ReviewSnapshot.Hunk> hunks;
    private final int[] offsets;

    public SourceUnit(String snapshotId, String path, Side side, String source,
                      CompilationUnit tree, List<ReviewSnapshot.Hunk> hunks) {
        this.snapshotId = snapshotId;
        this.path = path;
        this.side = side;
        this.source = source;
        this.tree = tree;
        this.hunks = hunks;
        var starts = java.util.stream.IntStream.builder().add(0);
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '\r' && i + 1 < source.length() && source.charAt(i + 1) == '\n') i++;
            if (c == '\r' || c == '\n') starts.add(i + 1);
        }
        this.offsets = starts.build().toArray();
    }

    public String path() { return path; }
    public CompilationUnit tree() { return tree; }

    /** 声明可能很长，另取实际变动行的原文。跨声明的变更按对应声明切分。 */
    public List<CodeEvidence> edits(List<CodeEvidence> declarations) {
        var result = new java.util.ArrayList<CodeEvidence>();
        for (var hunk : hunks) {
            int first = side == Side.NEW ? hunk.newStart() : hunk.oldStart();
            int count = side == Side.NEW ? hunk.newCount() : hunk.oldCount();
            if (count == 0) continue;
            int last = first + count - 1;
            for (var declaration : declarations) {
                if (declaration.kind() != Kind.METHOD && declaration.kind() != Kind.FIELD) continue;
                int start = Math.max(first, declaration.startLine());
                int end = Math.min(last, declaration.endLine());
                if (end < start) continue;
                int begin = offsets[start - 1];
                int limit = Math.min(begin + 320, end < offsets.length ? offsets[end] : source.length());
                while (limit > begin && (source.charAt(limit - 1) == '\n' || source.charAt(limit - 1) == '\r'
                        || Character.isHighSurrogate(source.charAt(limit - 1)))) limit--;
                var snippet = source.substring(begin, limit);
                if (snippet.isBlank()) continue;
                result.add(new CodeEvidence(snapshotId, path, side, snippet, declaration.symbol(),
                        declaration.resolution(), Kind.CHANGE, start, end, true, null, declaration.reason(), "变更行"));
            }
        }
        return result;
    }

    public boolean changed(int line) { return changed(line, line); }

    private boolean changed(int start, int end) {
        for (var hunk : hunks) {
            int first = side == Side.NEW ? hunk.newStart() : hunk.oldStart();
            int count = side == Side.NEW ? hunk.newCount() : hunk.oldCount();
            if (count > 0 && first <= end && first + count > start) return true;
        }
        return false;
    }

    public CodeEvidence evidence(Node node, Kind kind, String symbol, String caller, Reason reason, String detail) {
        var range = node.getRange().orElseThrow();
        int begin = offsets[range.begin.line - 1] + range.begin.column - 1;
        int end = Math.min(offsets[range.end.line - 1] + range.end.column, begin + 320);
        if (end < source.length() && Character.isLowSurrogate(source.charAt(end))) end--;
        return new CodeEvidence(snapshotId, path, side, source.substring(begin, end), symbol,
                reason == Reason.NONE ? Resolution.RESOLVED : Resolution.UNKNOWN, kind,
                range.begin.line, range.end.line, changed(range.begin.line, range.end.line), caller, reason, detail);
    }
}
