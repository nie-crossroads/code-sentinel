package io.github.codesentinel.core.review;

import io.github.codesentinel.core.model.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static io.github.codesentinel.core.model.ReviewSnapshot.Side;

/** 只信任本轮快照。先限定变更侧和行区间，再按原文、可选声明签名核对。 */
final class EvidenceVerifier {
    private final ReviewSnapshot snapshot;
    private final List<CodeEvidence> evidence;

    EvidenceVerifier(ReviewSnapshot snapshot, List<CodeEvidence> evidence) {
        this.snapshot = snapshot;
        this.evidence = evidence;
    }

    Finding verify(Proposal proposal, Finding.Source source) {
        if (!snapshot.id().equals(proposal.snapshotId())) throw new IllegalArgumentException("快照不符");
        var c = proposal.candidate();
        var change = snapshot.changes().stream().filter(f -> f.path().equals(c.path())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("目标不属于本组"));
        String path = c.side() == Side.NEW ? change.newPath() : change.oldPath();
        if (path == null) throw new IllegalArgumentException("变更侧不存在");
        var lines = snapshot.reader().readFile(path, c.side()).orElseThrow().lines().toList();
        var snippet = c.snippet().lines().toList();
        if (snippet.size() > 32 || snippet.getFirst().isBlank() || snippet.getLast().isBlank()) {
            throw new IllegalArgumentException("证据行范围无效");
        }
        var methods = evidence.stream().filter(e -> e.kind() == CodeEvidence.Kind.METHOD
                && e.path().equals(path) && e.side() == c.side() && e.symbol() != null).toList();
        var matches = new TreeMap<Integer, String>();
        for (var h : change.hunks()) {
            int start = c.side() == Side.NEW ? h.newStart() : h.oldStart();
            int count = c.side() == Side.NEW ? h.newCount() : h.oldCount();
            if (count == 0) continue;
            for (int i = Math.max(1, start - snippet.size() + 1); i < start + count; i++) {
                int end = i + snippet.size() - 1;
                if (end > lines.size() || !matches(lines, i, snippet)) continue;
                String symbol = enclosing(methods, i, end);
                if (proposal.symbol() != null && !proposal.symbol().equals(symbol)) continue;
                matches.put(i, symbol);
            }
        }
        if (matches.isEmpty() || proposal.line() != null && !matches.containsKey(proposal.line())) {
            throw new IllegalArgumentException("片段、方法或行号不符合本轮变更");
        }
        boolean unique = matches.size() == 1;
        int start = matches.firstKey();
        String symbol = unique ? matches.get(start) : proposal.symbol();
        String original = String.join("\n", lines.subList(start - 1, start - 1 + snippet.size()));
        var reason = !unique ? CodeEvidence.Reason.AMBIGUOUS
                : symbol == null ? CodeEvidence.Reason.UNRESOLVED : CodeEvidence.Reason.NONE;
        var proof = new CodeEvidence(snapshot.id(), c.path(), c.side(), unique ? original : c.snippet(), symbol,
                reason == CodeEvidence.Reason.NONE ? CodeEvidence.Resolution.RESOLVED : CodeEvidence.Resolution.UNKNOWN,
                CodeEvidence.Kind.CHANGE, start, start + snippet.size() - 1, true, null, reason,
                unique ? "原文与变更匹配" : "多处变更含相同片段，仅定位到文件");
        String anchor = c.snippet();
        // 同一处表达式可被引为短片段或整条 return 语句。只接受同一方法内的唯一匹配。
        if (unique && c.rule().equals("CS-JAVA-001")) {
            var amounts = evidence.stream().filter(e -> e.kind() == CodeEvidence.Kind.AMOUNT && e.path().equals(path)
                            && e.side() == c.side() && e.startLine() == start && Objects.equals(symbol, e.caller()))
                    .map(e -> e.snippet().replace("\r\n", "\n").replace('\r', '\n'))
                    .filter(text -> text.contains(c.snippet()) || c.snippet().contains(text)).limit(2).toList();
            if (amounts.size() == 1) anchor = amounts.getFirst();
        }
        String id = fingerprint(c.rule(), c.path(), c.side().name(), Objects.toString(symbol, ""),
                anchor.strip().replaceAll("\\s+", " "));
        return new Finding(c, proof, id, unique ? start : null, Set.of(source), null);
    }

    private static boolean matches(List<String> lines, int line, List<String> snippet) {
        if (snippet.size() == 1) return lines.get(line - 1).contains(snippet.getFirst());
        if (!lines.get(line - 1).endsWith(snippet.getFirst())
                || !lines.get(line + snippet.size() - 2).startsWith(snippet.getLast())) return false;
        for (int i = 1; i < snippet.size() - 1; i++) {
            if (!lines.get(line + i - 1).equals(snippet.get(i))) return false;
        }
        return true;
    }

    private static String enclosing(List<CodeEvidence> methods, int start, int end) {
        String symbol = null;
        for (var method : methods) {
            if (method.startLine() > start || method.endLine() < end) continue;
            if (symbol != null) return null;
            symbol = method.symbol();
        }
        return symbol;
    }

    private static String fingerprint(String... parts) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(String.join("\0", parts).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    static List<Finding> merge(List<Finding> verified) {
        var distinct = new LinkedHashMap<String, Finding>();
        for (var finding : verified) {
            distinct.merge(finding.fingerprint(), finding, (left, right) -> {
                var sources = EnumSet.copyOf(left.sources());
                sources.addAll(right.sources());
                var best = left.candidate().severity().compareTo(right.candidate().severity()) < 0 ? left : right;
                // 只对同一指纹且确有本地规则来源的金额问题采用已验算的文案。
                // 模型可能在标题、验证步骤和复核理由中分别引入错误数字。
                if ("CS-JAVA-001".equals(best.candidate().rule()) && sources.contains(Finding.Source.RULE)) {
                    var local = left.sources().contains(Finding.Source.RULE) ? left : right;
                    return new Finding(local.candidate().withSeverity(best.candidate().severity()), local.evidence(),
                            local.fingerprint(), local.line(), sources, "以入参代表原始十进制金额为前提，已用本地 Java 验算。");
                }
                return new Finding(best.candidate(), best.evidence(), best.fingerprint(), best.line(), sources,
                        right.assumption() == null ? left.assumption() : right.assumption());
            });
        }
        return distinct.values().stream().sorted(Comparator.comparing((Finding f) -> f.candidate().severity())
                .thenComparing(f -> f.candidate().path()).thenComparing(Finding::line, Comparator.nullsLast(Integer::compare))
                .thenComparing(f -> f.candidate().rule()).thenComparing(Finding::fingerprint)).toList();
    }
}
