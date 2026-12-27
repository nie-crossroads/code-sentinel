package io.github.codesentinel.core.review;

import io.github.codesentinel.core.model.*;
import org.junit.jupiter.api.Test;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.Kind.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.Side.NEW;
import static org.junit.jupiter.api.Assertions.*;

class FullReviewMergeTest {
    private static final String API = "pkg.ItemMapper.update(pkg.Item)";
    private static final String SAVE = "pkg.ItemService.save(pkg.Item)";
    private static final String COUNT = "更新未校验影响行数，仍报告成功";
    private static final String CALL_SITE = "mapper.update(item)";

    private CodeEvidence evidence(String path, String snippet, String symbol, String caller, int line,
                                  CodeEvidence.Kind kind) {
        return new CodeEvidence("s", path, NEW, snippet, symbol, CodeEvidence.Resolution.RESOLVED, kind,
                line, line, true, caller, CodeEvidence.Reason.NONE, "");
    }

    private Finding issue(CodeEvidence proof, String title, FindingCandidate.Severity severity) {
        var candidate = new FindingCandidate("java", severity, title, proof.path(), NEW, proof.snippet(),
                "触发", "影响", "建议", "验证");
        return new Finding(candidate, proof, proof.path() + title, proof.startLine());
    }

    private final Finding declaration = issue(evidence("ItemMapper.java", "int update(Item item);", API, null,
            5, CHANGE), COUNT, FindingCandidate.Severity.HIGH);
    private final Finding caller = issue(evidence("ItemService.java", CALL_SITE + ";", SAVE, null,
            23, CHANGE), COUNT, FindingCandidate.Severity.MEDIUM);
    private final CodeEvidence ignored = evidence("ItemService.java", CALL_SITE, API, SAVE, 23, IGNORED_UPDATE);
    private final CodeEvidence call = evidence("ItemService.java", CALL_SITE, API, SAVE, 23, CALL);

    private CodeAnalysis analysis(CodeEvidence... evidence) {
        return new CodeAnalysis("s", List.of(evidence), List.of(), Map.of());
    }

    @Test void matchingVerifiedCallerPreservesStrongerRiskAndDecisionLocation() {
        var result = FullReviewMerge.merge(List.of(declaration, caller), analysis(ignored, call));
        assertEquals(1, result.size());
        assertEquals(caller.evidence(), result.getFirst().evidence());
        assertEquals(caller.fingerprint(), result.getFirst().fingerprint());
        assertEquals(FindingCandidate.Severity.HIGH, result.getFirst().candidate().severity());
    }

    @Test void unresolvedDifferentCausesOrMultipleCallSitesStaySeparate() {
        var both = List.of(declaration, caller);
        assertEquals(2, FullReviewMerge.merge(both, analysis(call)).size());
        assertEquals(2, FullReviewMerge.merge(both, analysis(ignored, call,
                evidence("Other.java", CALL_SITE, API, "Other.run()", 10, CALL))).size());
        assertEquals(2, FullReviewMerge.merge(both, analysis(ignored, call,
                evidence("Other.java", CALL_SITE, API, "Other.run()", 10, IGNORED_UPDATE))).size());
        var unrelated = issue(declaration.evidence(), "事务中先删除文件", FindingCandidate.Severity.MEDIUM);
        assertEquals(2, FullReviewMerge.merge(List.of(unrelated, caller), analysis(call, ignored)).size());
    }
}
