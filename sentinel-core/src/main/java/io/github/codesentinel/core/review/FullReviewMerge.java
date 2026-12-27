package io.github.codesentinel.core.review;

import io.github.codesentinel.core.model.*;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.Kind.*;
import static io.github.codesentinel.core.model.CodeEvidence.Resolution.RESOLVED;

/** 全量组之间可能分别在接口声明和调用处报告同一项未检查的更新。只折叠可唯一证明的链路。 */
final class FullReviewMerge {
    private FullReviewMerge() {}

    static List<Finding> merge(List<Finding> findings, CodeAnalysis analysis) {
        var distinct = EvidenceVerifier.merge(findings);
        var updates = new HashMap<String, Set<CodeEvidence>>();
        var calls = new HashMap<String, Set<String>>();
        for (var item : analysis.evidence()) {
            if (item.side() != ReviewSnapshot.Side.NEW || item.resolution() != RESOLVED) continue;
            if (item.kind() == IGNORED_UPDATE) {
                updates.computeIfAbsent(item.symbol(), ignored -> new HashSet<>()).add(item);
            } else if (item.kind() == CALL) {
                calls.computeIfAbsent(item.symbol(), ignored -> new HashSet<>()).add(item.path() + ":" + item.startLine());
            }
        }
        var remove = new HashSet<String>();
        var replacements = new HashMap<String, Finding>();
        for (var declaration : distinct) {
            var proof = declaration.evidence();
            if (proof.symbol() == null || declaration.line() == null || !proof.path().endsWith("Mapper.java")
                    || !proof.snippet().strip().endsWith(";") || !rowCount(declaration)) continue;
            var sites = updates.get(proof.symbol());
            if (sites == null || sites.size() != 1) continue;
            var site = sites.iterator().next();
            if (site.caller() == null || !Set.of(site.path() + ":" + site.startLine()).equals(calls.get(proof.symbol()))) continue;
            var matching = distinct.stream().filter(issue -> site.path().equals(issue.evidence().path())
                    && site.caller().equals(issue.evidence().symbol()) && Objects.equals(issue.line(), site.startLine())
                    && issue.evidence().snippet().contains(site.snippet()) && rowCount(issue)).toList();
            if (matching.size() != 1) continue;
            var caller = matching.getFirst();
            var combined = replacements.getOrDefault(caller.fingerprint(), caller);
            var sources = EnumSet.copyOf(combined.sources());
            sources.addAll(declaration.sources());
            var severity = combined.candidate().severity().compareTo(declaration.candidate().severity()) < 0
                    ? combined.candidate().severity() : declaration.candidate().severity();
            replacements.put(caller.fingerprint(), new Finding(combined.candidate().withSeverity(severity),
                    caller.evidence(), caller.fingerprint(), caller.line(), sources, caller.assumption()));
            remove.add(declaration.fingerprint());
        }
        if (remove.isEmpty()) return distinct;
        return EvidenceVerifier.merge(distinct.stream().filter(f -> !remove.contains(f.fingerprint()))
                .map(f -> replacements.getOrDefault(f.fingerprint(), f)).toList());
    }

    private static boolean rowCount(Finding finding) {
        var candidate = finding.candidate();
        String title = candidate.title();
        return candidate.rule().equals("IGNORED_UPDATE") || (title.contains("更新") || title.contains("update"))
                && (title.contains("行数") || title.contains("零行") || title.contains("0 行") || title.contains("0行"))
                && (title.contains("忽略") || title.contains("未检查") || title.contains("未校验") || title.contains("不检查"));
    }
}
