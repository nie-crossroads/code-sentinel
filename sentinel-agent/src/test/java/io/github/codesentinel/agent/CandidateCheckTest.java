package io.github.codesentinel.agent;

import io.github.codesentinel.core.model.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static io.github.codesentinel.core.model.CodeEvidence.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.Side.*;

class CandidateCheckTest {
    private static final String SNIPPET = "balance.movePointRight(2).longValueExact()";
    private final CodeEvidence proof = new CodeEvidence("s","Price.java",NEW,SNIPPET,"Price.send()",Resolution.RESOLVED,
            Kind.CHANGE, 5,5,true,null,Reason.NONE,"");
    private final Finding finding = new Finding(new FindingCandidate("AMT", FindingCandidate.Severity.HIGH,
            "元转分方向错","Price.java",NEW,SNIPPET,"元转分","金额错误","检查单位","核实到账"),proof,"id",5);

    private CodeEvidence shift(String snapshot, String path, ReviewSnapshot.Side side, int line, String method) {
        return new CodeEvidence(snapshot, path, side, SNIPPET, "java.math.BigDecimal.movePointRight(int)",
                Resolution.RESOLVED, Kind.EXACT_SHIFT, line, line, true, method, Reason.NONE, "");
    }

    @Test
    void evidenceMustBindToOneExactLocationAndCaller() {
        var matched = shift("s","Price.java",NEW,5,"Price.send()");
        assertEquals(CandidateCheck.RIGHT, CandidateCheck.bind(finding,List.of(proof,matched)));
        assertEquals(CandidateCheck.NONE, CandidateCheck.bind(finding,List.of(matched,matched)));
        assertEquals(CandidateCheck.NONE, CandidateCheck.bind(finding,List.of(
                shift("other","Price.java",NEW,5,"Price.send()"),
                shift("s","Other.java",NEW,5,"Price.send()"),
                shift("s","Price.java",OLD,5,"Price.send()"),
                shift("s","Price.java",NEW,4,"Price.send()"),
                shift("s","Price.java",NEW,5,"Price.send(long)"))));
        assertEquals(CandidateCheck.NONE, CandidateCheck.bind(
                new Finding(finding.candidate(),proof,"id",null),List.of(matched)));
    }

    @Test
    void distinguishesClaimsFromRecommendationsAndSeparateEffects() {
        assertFalse(CandidateCheck.SQL_ALIGNED.contradicts("先删后写与先写后删，两者顺序反了"));
        assertFalse(CandidateCheck.SQL_ALIGNED.contradicts("不是实参顺序颠倒，是缺少租户隔离"));
        assertTrue(CandidateCheck.SQL_ALIGNED.contradicts("SQL 占位符从左到右为列 A、B，实参为 a 和 b，两者顺序反了"));
        assertFalse(CandidateCheck.SQL_PERMUTED.contradicts("SQL 参数顺序颠倒"));
        assertFalse(CandidateCheck.JOINS.contradicts("业务要求传播属性应为 REQUIRES_NEW，当前加入了外层"));
        assertFalse(CandidateCheck.ROLLBACK.contradicts("本地回滚后外部系统的原记录丢失"));
        assertFalse(CandidateCheck.PLAIN.contradicts("不保证双方标度均为2，toPlainString 会丢掉所要求的两位格式"));
        assertFalse(CandidateCheck.RIGHT.contradicts("元转分后再次右移，金额放大100倍"));
        assertFalse(CandidateCheck.LEFT.contradicts("元转分时实际左移了两位"));
        assertTrue(CandidateCheck.RIGHT.contradicts("输入为元，输出单位为分，金额被放大１００倍"));
        assertTrue(CandidateCheck.ROLLBACK.contradicts("回滚使删除被撤销，原记录仍消失"));
    }
}
