package io.github.codesentinel.git;

import com.github.difflib.DiffUtils;
import com.github.difflib.algorithm.myers.MyersDiffWithLinearSpace;
import io.github.codesentinel.core.model.ReviewSnapshot.Change;
import io.github.codesentinel.core.model.ReviewSnapshot.Hunk;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static io.github.codesentinel.core.model.ReviewSnapshot.Selection.*;

/** 只比较已冻结的文本，不让 Git 驱动、外部过滤器或磁盘的下一次修改参与行号计算。 */
final class DiffParser {
    private static final int MAX_DIFF_LINES = 20_000;

    static List<Change> compare(Map<String, FrozenFile> before, Map<String, FrozenFile> after, boolean workspace) {
        var changes = new ArrayList<Change>();
        var removed = new TreeSet<>(before.keySet());
        removed.removeAll(after.keySet());
        var added = new TreeSet<>(after.keySet());
        added.removeAll(before.keySet());
        for (var entry : after.entrySet()) {
            String path = entry.getKey();
            FrozenFile old = before.get(path), current = entry.getValue();
            if (old == null) continue;
            if (old.version().equals(current.version())) continue;
            if (workspace && old.text() != null && current.text() != null && old.mode().equals(current.mode())
                    && normalize(old.text()).equals(normalize(current.text()))) continue;
            changes.add(change(path, path, old, current));
        }

        // 优先按完整内容配对，再对少量同时移动和编辑的 Java 文件做相似度检查。
        var sources = new HashMap<String, ArrayDeque<String>>();
        for (String path : removed) {
            FrozenFile file = before.get(path);
            if (file.selection() == INCLUDED) {
                sources.computeIfAbsent(file.version(), key -> new ArrayDeque<>()).add(path);
            }
        }
        for (String path : List.copyOf(added)) {
            FrozenFile file = after.get(path);
            var candidates = sources.get(file.version());
            if (file.selection() == INCLUDED && candidates != null && !candidates.isEmpty()) {
                String old = candidates.removeFirst();
                changes.add(change(old, path, before.get(old), file));
                removed.remove(old);
                added.remove(path);
            }
        }
        boolean matchEdits = (long) removed.size() * added.size() <= 256;
        for (String path : added) {
            String source = matchEdits && !removed.isEmpty() ? similar(removed, before, after.get(path)) : null;
            if (source != null) removed.remove(source);
            changes.add(change(source, path, source == null ? null : before.get(source), after.get(path)));
        }
        for (String path : removed) changes.add(change(path, null, before.get(path), null));
        changes.sort(Comparator.comparing(Change::path));
        return changes;
    }

    private static String normalize(String text) {
        return text.replace("\r\n", "\n");
    }

    // 不凭文件名猜测重命名。最高分并列时仍然分别列为删除和新增。
    private static String similar(Iterable<String> removed, Map<String, FrozenFile> before, FrozenFile target) {
        if (target.text() == null || target.text().isBlank() || tooManyLines(target.text())) return null;
        var lines = target.text().lines().toList();
        String candidate = null;
        double best = 0;
        for (String old : removed) {
            String source = before.get(old).text();
            if (source == null || source.isBlank() || tooManyLines(source)) continue;
            var available = new HashMap<String, Integer>();
            source.lines().forEach(line -> available.merge(line, 1, Integer::sum));
            long shared = 0;
            for (String line : lines) {
                if (available.getOrDefault(line, 0) > 0) {
                    shared += line.length() + 1;
                    available.merge(line, -1, Integer::sum);
                }
            }
            double score = (double) shared / Math.max(source.length(), target.text().length());
            if (score > best) {
                best = score;
                candidate = old;
            } else if (score == best) candidate = null;
        }
        return best >= 0.5 ? candidate : null;
    }

    private static Change change(String oldPath, String newPath, FrozenFile old, FrozenFile current) {
        if (current != null && current.selection() != INCLUDED)
            return new Change(oldPath, newPath, current.selection(), current.reason(), List.of());
        if (old != null && old.selection() != INCLUDED)
            return new Change(oldPath, newPath, old.selection(), old.reason(), List.of());
        String before = old == null ? "" : old.text();
        String after = current == null ? "" : current.text();
        int oldLines = (int) before.lines().limit(MAX_DIFF_LINES + 1).count();
        int newLines = (int) after.lines().limit(MAX_DIFF_LINES + 1).count();
        if (oldLines + newLines > MAX_DIFF_LINES) {
            return new Change(oldPath, newPath, FAILED, "变更文件两侧总行数超过 20000", List.of());
        }
        // 全量和新文件只需计数，避免为整份源码分配逐行字符串和差异列表。
        if (oldLines == 0 || newLines == 0) {
            var hunks = oldLines == newLines ? List.<Hunk>of() : List.of(
                    new Hunk(oldLines == 0 ? 0 : 1, oldLines, newLines == 0 ? 0 : 1, newLines));
            return new Change(oldPath, newPath, INCLUDED, null, hunks);
        }
        var left = lines(before);
        var right = lines(after);
        var hunks = new ArrayList<Hunk>();
        var patch = DiffUtils.diff(left, right, new MyersDiffWithLinearSpace<>());
        for (var delta : patch.getDeltas()) {
            var a = delta.getSource();
            var b = delta.getTarget();
            int oldOffset = a.getPosition(), newOffset = b.getPosition();
            int oldCount = a.size(), newCount = b.size();
            // 线性空间算法常把替换拆成连续的插入和删除，合并为一个变更区间。
            if (!hunks.isEmpty()) {
                var last = hunks.getLast();
                int previousOld = last.oldStart() - Math.min(1, last.oldCount());
                int previousNew = last.newStart() - Math.min(1, last.newCount());
                if (previousOld + last.oldCount() == oldOffset && previousNew + last.newCount() == newOffset) {
                    hunks.removeLast();
                    oldOffset = previousOld;
                    newOffset = previousNew;
                    oldCount += last.oldCount();
                    newCount += last.newCount();
                }
            }
            hunks.add(new Hunk(oldOffset + Math.min(1, oldCount), oldCount, newOffset + Math.min(1, newCount), newCount));
        }
        return new Change(oldPath, newPath, INCLUDED, null, hunks);
    }

    private static List<String> lines(String text) {
        // 保留末行是否有换行的信息。
        return text.isEmpty() ? List.of() : List.of(normalize(text).split("(?<=\n)"));
    }

    private static boolean tooManyLines(String text) {
        return text.lines().limit(MAX_DIFF_LINES + 1).count() > MAX_DIFF_LINES;
    }
}
