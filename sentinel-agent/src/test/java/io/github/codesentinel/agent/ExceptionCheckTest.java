package io.github.codesentinel.agent;

import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.Finding;
import io.github.codesentinel.core.model.FindingCandidate;
import io.github.codesentinel.core.model.ReviewSnapshot.Side;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.github.codesentinel.core.model.CodeEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

class ExceptionCheckTest {
    private static final String FILE = "ProofRelease.java";
    private static final String METHOD = "ProofRelease.release(java.lang.String, int)";
    private static final String ENTRY = "public void release(String proof, int revision) {";
    private static final String RUNTIME = "java.lang.IllegalStateException";
    private static final String CHECKED = "java.io.IOException";

    private static Finding finding(Side side, String symbol, Integer line) {
        var proof = new CodeEvidence("snapshot", FILE, side, ENTRY, symbol,
                symbol == null ? Resolution.UNKNOWN : Resolution.RESOLVED, Kind.CHANGE, 17, 17, true, null,
                symbol == null ? Reason.UNRESOLVED : Reason.NONE, "");
        var candidate = new FindingCandidate("PARTIAL_COMMIT", FindingCandidate.Severity.HIGH,
                "历史记录可能部分提交", FILE, side, ENTRY, "打印失败", "历史记录残留", "核实事务边界", "模拟队列关闭");
        return new Finding(candidate, proof, "id", line);
    }

    private static CodeEvidence fact(String snapshot, String path, Side side, String caller,
                                     Kind kind, String exception, Reason reason) {
        return new CodeEvidence(snapshot, path, side, "desk.enqueue(proof);", exception,
                reason == Reason.NONE ? Resolution.RESOLVED : Resolution.UNKNOWN,
                kind, 20, 20, true, caller, reason, "");
    }

    private static CodeEvidence fact(Kind kind, String exception) {
        return fact("snapshot", FILE, Side.NEW, METHOD, kind, exception, Reason.NONE);
    }

    private static ExceptionCheck bind(CodeEvidence... facts) {
        return ExceptionCheck.bind(finding(Side.NEW, METHOD, 17), List.of(facts));
    }

    @Test
    void recognizesTheObservedMisclassificationAcrossSentencesAndCallLines() {
        var check = bind(fact(Kind.UNCHECKED_TYPE, RUNTIME));
        assertTrue(check.active());
        assertTrue(check.contradicts("入口 release 经代理开启事务，历史写入加入同一事务；随后 enqueue 按合同抛 "
                + "IllegalStateException。该受检异常不属于默认回滚规则，且 release 未声明 rollbackFor。"));
        assertTrue(check.contradicts("IllegalStateException 是受检异常，默认不回滚。"));
        assertTrue(check.contradicts("java.lang.IllegalStateException 属于受检异常。"));
    }

    @Test
    void checksBothDirectionsAndBindsEachClaimToItsOwnException() {
        var check = bind(fact(Kind.CHECKED_TYPE, CHECKED), fact(Kind.UNCHECKED_TYPE, RUNTIME));
        assertTrue(check.contradicts("IOException 是非受检异常，会触发默认回滚。"));
        assertTrue(check.contradicts("IOException 是运行时异常。"));
        assertFalse(check.contradicts("IOException 是受检异常，IllegalStateException 是非受检异常。"));
        assertFalse(check.contradicts("IllegalStateException 是运行时异常。IOException 是受检异常。"));
    }

    @Test
    void doesNotInferATypeConflictFromNegationOrASeparateTransactionRisk() {
        var check = bind(fact(Kind.UNCHECKED_TYPE, RUNTIME), fact(Kind.CHECKED_TYPE, CHECKED));
        for (String reason : List.of(
                "IllegalStateException 并非受检异常。",
                "不能说 IllegalStateException 是受检异常。",
                "IllegalStateException 不是受检异常，外层已回滚。",
                "IOException 不是运行时异常。",
                "IllegalStateException 是非受检异常，但 REQUIRES_NEW 的写入已独立提交，外层回滚无法撤销。",
                "IllegalStateException 被捕获且未设置 rollbackOnly，先前写入仍可能提交。",
                "noRollbackFor 显式排除 IllegalStateException，默认回滚行为被覆盖。",
                "受检异常一般不触发默认回滚。本次存在独立提交。",
                "订单号使用了错误的租户标识，重试时可能写入其他租户。")) {
            assertFalse(check.contradicts(reason), reason);
        }
    }

    @Test
    void repeatedCallSitesDoNotInvalidateTheSameResolvedType() {
        var prior = new CodeEvidence("snapshot", FILE, Side.NEW, "desk.check();", RUNTIME, Resolution.RESOLVED,
                Kind.UNCHECKED_TYPE, 19, 19, false, METHOD, Reason.NONE, "");
        assertTrue(bind(prior).contradicts("IllegalStateException 是受检异常。"));
        var repeated = bind(prior, fact(Kind.UNCHECKED_TYPE, RUNTIME));
        assertTrue(repeated.contradicts("IllegalStateException 属于受检异常。"));
        var conflict = bind(prior, fact(Kind.CHECKED_TYPE, RUNTIME));
        assertFalse(conflict.contradicts("IllegalStateException 属于受检异常。"));
        assertFalse(conflict.contradicts("java.lang.IllegalStateException 是非受检异常。"));
    }

    @Test
    void conflictingSimpleNamesRequireAnExactQualifiedReference() {
        var check = bind(fact(Kind.CHECKED_TYPE, "archive.RejectedException"),
                fact(Kind.UNCHECKED_TYPE, "delivery.RejectedException"));
        assertFalse(check.contradicts("RejectedException 是受检异常。"));
        assertFalse(check.contradicts("RejectedException 是非受检异常。"));
        assertTrue(check.contradicts("delivery.RejectedException 是受检异常。"));
        assertTrue(check.contradicts("archive.RejectedException 是非受检异常。"));
        assertFalse(check.contradicts("delivery.RejectedException 是非受检异常。"));
        assertFalse(check.contradicts("other.RejectedException 是受检异常。"));
    }

    @Test
    void unrelatedTypesCannotBorrowTheSimpleNameOfTheBoundType() {
        var check = bind(fact(Kind.UNCHECKED_TYPE, RUNTIME));
        assertFalse(check.contradicts("CustomIllegalStateException 是受检异常。"));
        assertFalse(check.contradicts("other.IllegalStateException 是受检异常。"));
        assertFalse(check.contradicts("IOException 是非受检异常。"));
    }

    @Test
    void excludesOtherSnapshotsFilesSidesOverloadsAndUnresolvedSymbols() {
        var check = bind(
                fact("other", FILE, Side.NEW, METHOD, Kind.UNCHECKED_TYPE, RUNTIME, Reason.NONE),
                fact("snapshot", "Other.java", Side.NEW, METHOD, Kind.UNCHECKED_TYPE, RUNTIME, Reason.NONE),
                fact("snapshot", FILE, Side.OLD, METHOD, Kind.UNCHECKED_TYPE, RUNTIME, Reason.NONE),
                fact("snapshot", FILE, Side.NEW, "ProofRelease.release(java.lang.String, long)",
                        Kind.UNCHECKED_TYPE, RUNTIME, Reason.NONE),
                fact("snapshot", FILE, Side.NEW, METHOD, Kind.UNCHECKED_TYPE, RUNTIME, Reason.UNRESOLVED),
                fact(Kind.CHECKED_ROLLBACK, RUNTIME));
        assertFalse(check.active());
        assertFalse(check.contradicts("IllegalStateException 是受检异常。"));
        assertFalse(bind().active());
    }

    @Test
    void requiresOneLocatedNewSideCandidateWithAnEnclosingMethod() {
        var facts = List.of(fact(Kind.UNCHECKED_TYPE, RUNTIME));
        assertFalse(ExceptionCheck.bind(finding(Side.NEW, METHOD, null), facts).active());
        assertFalse(ExceptionCheck.bind(finding(Side.NEW, null, 17), facts).active());
        var old = fact("snapshot", FILE, Side.OLD, METHOD, Kind.UNCHECKED_TYPE, RUNTIME, Reason.NONE);
        assertFalse(ExceptionCheck.bind(finding(Side.OLD, METHOD, 17), List.of(old)).active());
    }
}
