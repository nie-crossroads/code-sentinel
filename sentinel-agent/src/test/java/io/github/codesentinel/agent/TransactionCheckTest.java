package io.github.codesentinel.agent;

import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.Finding;
import io.github.codesentinel.core.model.FindingCandidate;
import io.github.codesentinel.core.model.ReviewSnapshot.Side;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static io.github.codesentinel.core.model.CodeEvidence.*;
import static io.github.codesentinel.core.model.CodeEvidence.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class TransactionCheckTest {
    private static final String FILE = "Handler.java";
    private static final String METHOD = "Handler.handle(Job)";
    private static final String LISTENER = "org.springframework.transaction.event.TransactionalEventListener";
    private static final String ERROR = "java.text.ParseException";

    private static Finding candidate(String title) {
        var original = new CodeEvidence("snap", FILE, Side.NEW, "notify(job);", METHOD, Resolution.RESOLVED,
                CHANGE, 19, 19, true, null, Reason.NONE, "");
        var finding = new FindingCandidate("TX", FindingCandidate.Severity.HIGH, title, FILE, Side.NEW,
                original.snippet(), "业务失败", "消息异常", "核验处理顺序", "测试失败路径");
        return new Finding(finding, original, "key", 19);
    }

    private static CodeEvidence fact(Kind kind) {
        return fact("snap", FILE, Side.NEW, METHOD, kind, kind == TX_EXPLICIT_ROLLBACK ? ERROR : LISTENER, Reason.NONE);
    }

    private static CodeEvidence fact(String snapshot, String path, Side side, String caller, Kind kind,
                                     String symbol, Reason reason) {
        return new CodeEvidence(snapshot, path, side, "@Annotation", symbol,
                reason == Reason.NONE ? Resolution.RESOLVED : Resolution.UNKNOWN, kind, 16, 16,
                false, caller, reason, "");
    }

    private static TransactionCheck check(String title, Kind kind) {
        return TransactionCheck.bind(candidate(title), List.of(fact(kind)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "AFTER_COMMIT 监听在数据库延迟外键检查之前发出消息",
            "AFTER_COMMIT 在数据库提交前触发，延迟外键失败回滚时仍发出消息",
            "AFTER_COMMIT 在延迟外键校验前触发",
            "事务最终回滚的情况下仍发出消息",
            "监听器执行后才进行物理提交"})
    void cannotPublishPrematurePhaseEvenAfterRewritingOnlyTheReason(String title) {
        var check = check(title, TX_AFTER_COMMIT);
        assertTrue(check.active());
        assertTrue(check.feedback().contains("成功提交后"));
        assertTrue(check.contradicts("violated", "延迟外键检查可能失败，消息不可撤销"));
        assertFalse(check.contradicts("protected", "提交失败不会调用此监听器"));
    }

    @Test
    void checksTheReasonIndependentlyOfTheCandidateTitle() {
        var check = check("通知时机不正确", TX_AFTER_COMMIT);
        assertTrue(check.contradicts("violated", "AFTER_COMMIT 监听在事务提交过程中触发"));
        assertTrue(check.contradicts("violated", "事务回滚后仍会调用监听器"));
        assertTrue(check.contradicts("violated", "数据库物理提交与延迟约束检查尚未进行"));
        assertFalse(check.contradicts("protected", "事务提交失败时不触发监听器"));
        assertFalse(check.contradicts("unproven", "无证据说明实际发布处有事务"));
    }

    @Test
    void acknowledgingSuccessfulCommitAndRollbackProtectionRequiresProtected() {
        var check = check("发布事务回滚时仍会发送消息", TX_AFTER_COMMIT);
        assertTrue(check.contradicts("unproven", "AFTER_COMMIT 提交成功后才执行，回滚时不会调用"));
        assertTrue(check.contradicts("unproven", "提交失败不触发，监听仅在成功提交后回调"));
        assertFalse(check.contradicts("protected", "提交成功后才执行，回滚时不会调用"));
        assertFalse(check.contradicts("unproven", "提交成功后才执行，回滚时不会调用，但未展示发布方的实现"));
        assertFalse(check.contradicts("unproven", "提交成功后才执行，回滚时不会调用，业务约定不明"));
        assertFalse(check("消息发送失败时未重试", TX_AFTER_COMMIT)
                .contradicts("unproven", "提交成功后才执行，回滚时不会调用"));
    }

    @Test
    void otherFailuresAreNotProofOfPrematureDelivery() {
        var check = check("消息未送达", TX_AFTER_COMMIT);
        for (String reason : List.of(
                "AFTER_COMMIT 并非在提交前执行，成功后仍可能因网络故障丢失通知",
                "数据库已成功提交，监听失败无法回滚已提交的业务事务",
                "回调未捕获重试异常，无法再次发送",
                "另一个事务独立提交成功，外层回滚后仍会触发监听",
                "外部手动调用监听器，在事务回滚时仍发送消息",
                "无事务调用中存在独立调用路径")) {
            assertFalse(check.contradicts("violated", reason), reason);
        }
    }

    @Test
    void beforeCommitMayHaveIndependentCompensation() {
        var check = check("提交前发送消息", TX_BEFORE_COMMIT);
        assertTrue(check.feedback().contains("TX_BEFORE_COMMIT"));
        assertFalse(check.contradicts("violated", "BEFORE_COMMIT 提交前就已发出消息，事务回滚后外部动作仍有效"));
        assertTrue(check.contradicts("protected", "BEFORE_COMMIT 监听器仅在提交成功后才触发"));
        assertFalse(check.contradicts("protected", "使用同一事务写入消息表，提交失败无残留"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "方法注解 @Transactional(rollbackFor = ParseException.class)，读取失败时抛出的正是 ParseException，需核实 rollbackFor 语义。",
            "rollbackFor 已显式覆盖 java.text.ParseException，该受检类型逃逸。",
            "ParseException 虽在 rollbackFor 中被显式列出，但不在默认回滚范围。"})
    void exactProtectionIsNotAMissingRule(String reason) {
        var check = check("读取失败后事务可能提交", TX_EXPLICIT_ROLLBACK);
        assertTrue(check.feedback().contains("TX_EXPLICIT_ROLLBACK"));
        assertTrue(check.contradicts("unproven", reason));
        assertFalse(check.contradicts("protected", "ParseException 已显式覆盖，记录随事务撤销"));
    }

    @Test
    void exactRuleCannotBeReplacedByDefaults() {
        var check = check("受检异常导致写入保留", TX_EXPLICIT_ROLLBACK);
        assertTrue(check.contradicts("violated", "未声明 rollbackFor，ParseException 不触发回滚"));
        assertTrue(check.contradicts("violated", "java.text.ParseException 未配置 rollbackFor"));
        assertTrue(check.contradicts("violated", "rollbackFor 不覆盖 ParseException"));
        assertTrue(check("ParseException 不回滚", TX_EXPLICIT_ROLLBACK)
                .contradicts("violated", "写入仍可能保留"));
    }

    @Test
    void distinguishesTheConvertedCauseFromASecondEscapePath() {
        var check = check("校验抛 NumberFormatException，被 catch 转成受检异常 ParseException 后提交", TX_EXPLICIT_ROLLBACK);
        assertTrue(check.contradicts("unproven", "方法注解 @Transactional(rollbackFor = ParseException.class) 整体覆盖类默认配置，"
                + "noRollbackFor 为空；ParseException 虽在 rollbackFor 中被显式列出、由受检异常抛出，但按最具体规则整体取值，"
                + "此处仅该类型被声明回滚，运行时未设其他规则。读取失败时抛出的正是 ParseException，实际不在默认回滚"
                + "（RuntimeException/Error）范围且此处声明只覆盖 ParseException 之外的情形不适用；需核实 rollbackFor 语义。"));
        assertFalse(check.contradicts("unproven", "IOException 和 ParseException 均可逃逸，rollbackFor 只覆盖后者"));
    }

    @Test
    void otherFailuresAndMissingContractsKeepUnprovenAvailable() {
        var check = check("ParseException 可能导致数据残留", TX_EXPLICIT_ROLLBACK);
        assertFalse(check.contradicts("unproven", "rollbackFor 声明 ParseException，IOException 能否逃逸尚不明确"));
        assertFalse(check.contradicts("unproven", "rollbackFor = AnotherException.class，是否还有其他保护未知"));
        assertFalse(check.contradicts("unproven", "rollbackFor 已覆盖 ParseException，但缺少业务合同"));
        assertFalse(check.contradicts("unproven", "rollbackFor 已覆盖 ParseException，合同未说明失败时是否应保留状态"));
        assertFalse(check.contradicts("violated", "rollbackFor 覆盖 ParseException 但 IOException 不触发回滚"));
        assertTrue(check.contradicts("unproven", "rollbackFor = ParseException.class 已覆盖实际抛出的异常，"
                + "但 ParseException 不在默认回滚（RuntimeException/Error）范围，需核实 rollbackFor 语义。"));
    }

    @Test
    void permitsDistinctTransactionsExceptionsAndInsufficientEvidence() {
        var check = check("ParseException 对应记录可能提交", TX_EXPLICIT_ROLLBACK);
        for (String reason : List.of(
                "ParseException 触发回滚，但独立提交的历史不会回滚",
                "ParseException 被显式覆盖，但 REQUIRES_NEW 阶段的写入已经提交",
                "自调用绕过代理，ParseException 未触发回滚",
                "ParseException 仍触发回滚，违背业务要求保留写入的约定",
                "IOException 不触发回滚", "other.ParseException 不触发回滚", "NewParseException 不触发回滚")) {
            assertFalse(check.contradicts("violated", reason), reason);
        }
        assertFalse(check.contradicts("unproven", "rollbackFor 覆盖 ParseException，但无法确认是否经过代理"));
        assertFalse(check.contradicts("unproven", "ParseException 已显式覆盖，是否同一事务尚不清楚"));
        assertFalse(check.contradicts("unproven", "未展示写入方法的实现，缺少上下文"));
        assertFalse(check("IOException 引发错误", TX_EXPLICIT_ROLLBACK)
                .contradicts("violated", "rollbackFor 覆盖 ParseException 但不覆盖 IOException，因此后者不回滚"));
    }

    @Test
    void skipsUnresolvedAmbiguousOrUnrelatedFacts() {
        var c = candidate("回滚仍执行监听器");
        assertFalse(TransactionCheck.bind(c, List.of(
                fact("other", FILE, Side.NEW, METHOD, TX_AFTER_COMMIT, LISTENER, Reason.NONE),
                fact("snap", "Other.java", Side.NEW, METHOD, TX_AFTER_COMMIT, LISTENER, Reason.NONE),
                fact("snap", FILE, Side.OLD, METHOD, TX_AFTER_COMMIT, LISTENER, Reason.NONE),
                fact("snap", FILE, Side.NEW, "Handler.handle(int)", TX_AFTER_COMMIT, LISTENER, Reason.NONE),
                fact("snap", FILE, Side.NEW, METHOD, TX_AFTER_COMMIT, LISTENER, Reason.UNRESOLVED),
                fact(TX_JOINS))).active());
        assertFalse(TransactionCheck.bind(new Finding(c.candidate(), c.evidence(), "key", null),
                List.of(fact(TX_AFTER_COMMIT))).active());
        assertFalse(TransactionCheck.bind(c, List.of(fact(TX_AFTER_COMMIT), fact(TX_BEFORE_COMMIT))).active());
        assertFalse(TransactionCheck.bind(c, List.of(fact(TX_EXPLICIT_ROLLBACK),
                fact("snap", FILE, Side.NEW, METHOD, TX_EXPLICIT_ROLLBACK, "other.ParseException", Reason.NONE))).active());
        assertFalse(TransactionCheck.NONE.contradicts("violated", "提交失败仍然触发"));
    }
}
