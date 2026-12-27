package io.github.codesentinel.core.review;

import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.port.CodeAnalyzer;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/** 单组会话仅持有受限读取器，关闭后不能再发请求或追加发现。 */
public final class ReviewSession {
    private final ReviewGroup group;
    private final ReviewSnapshot snapshot;
    private final CodeAnalysis analysis;
    private final CodeAnalyzer analyzer;
    private final EvidenceVerifier verifier;
    private final RunBudget budget;
    private final LongSupplier clock;
    private final long deadline;
    private final boolean fullScan;
    private final List<ReviewRun.Event> events = new ArrayList<>();
    private final List<Finding> verified = new ArrayList<>();
    private Finding pending;
    private int calls;
    private boolean inFlight;
    private String phase;
    private boolean split;
    private boolean finished;
    private String failure;

    ReviewSession(ReviewGroup group, ReviewSnapshot snapshot, CodeAnalysis analysis,
                  CodeAnalyzer analyzer, RunBudget budget, LongSupplier clock, boolean fullScan) {
        this.group = group;
        this.snapshot = snapshot;
        this.analysis = analysis;
        this.analyzer = analyzer;
        this.budget = budget;
        this.clock = clock;
        this.fullScan = fullScan;
        deadline = clock.getAsLong() + group.budget().timeoutPerGroup().toNanos();
        verifier = new EvidenceVerifier(snapshot, analysis.evidence());
    }

    public ReviewGroup group() { return group; }
    public ReviewSnapshot snapshot() { return snapshot; }
    public CodeAnalysis analysis() { return analysis; }
    public boolean fullScan() { return fullScan; }
    public synchronized boolean hasPending() { return pending != null; }
    public synchronized int remainingRequests() { return group.budget().maxRounds() - calls; }
    public synchronized boolean canRecheck() {
        return remainingRequests() >= 2 && budget.stopped() == null && remaining() > 0;
    }
    public long remaining() { return deadline - clock.getAsLong(); }

    private void checkOpen() {
        if (remaining() <= 0) timeout();
        if (finished || failure != null) throw new IllegalStateException("会话已关闭");
    }

    public synchronized void beginRequest() {
        beginRequest("review");
    }

    public synchronized void beginRequest(String phase) {
        beginRequest(phase, 4096);
    }

    public synchronized void beginRequest(String phase, int fallbackCharge) {
        checkOpen();
        if (inFlight) throw new IllegalStateException("本组已有在途请求");
        if (calls >= group.budget().maxRounds()) {
            failGroup("工具轮数耗尽");
            throw new IllegalStateException(failure);
        }
        try {
            budget.begin(group.id(), phase, fallbackCharge);
        } catch (IllegalStateException stopped) {
            fail(budget.stopped());
            throw stopped;
        }
        this.phase = phase;
        inFlight = true;
        calls++;
    }

    public synchronized void endRequest(Integer tokens, int fallbackCharge) {
        if (!inFlight) throw new IllegalStateException("本组没有在途请求");
        budget.end(group.id(), phase, tokens, fallbackCharge);
        inFlight = false;
    }

    public synchronized void trace(String tool, String result) {
        if (!finished && failure == null) events.add(new ReviewRun.Event(tool, result));
    }

    synchronized void rule(Proposal proposal) {
        checkOpen();
        verified.add(verifier.verify(proposal, Finding.Source.RULE));
        trace("rule", "已核验");
    }

    public synchronized Finding validate(Proposal proposal) {
        checkOpen();
        return verifier.verify(proposal, Finding.Source.MODEL);
    }

    public synchronized Finding submit(Proposal proposal) {
        checkOpen();
        if (pending != null) throw new IllegalArgumentException("请先复核上一条候选");
        pending = validate(proposal);
        return pending;
    }

    public synchronized void resolve(boolean confirm, String reason) {
        checkOpen();
        if (pending == null || reason.isBlank()) throw new IllegalArgumentException("缺少待复核候选或复核依据");
        if (confirm) {
            var candidate = pending.candidate();
            var checked = analyzer.explanation(pending, analysis.evidence());
            if (checked.isPresent()) {
                var text = checked.get();
                candidate = new FindingCandidate(candidate.rule(), candidate.severity(), text.title(), candidate.path(),
                        candidate.side(), candidate.snippet(), text.trigger(), text.impact(), text.advice(), text.verify());
                reason = text.assumption();
            }
            verified.add(new Finding(candidate, pending.evidence(), pending.fingerprint(), pending.line(), pending.sources(), reason));
        }
        pending = null;
    }

    public synchronized void finish() {
        checkOpen();
        if (inFlight) throw new IllegalStateException("本组仍有在途请求");
        if (pending != null) throw new IllegalArgumentException("存在未复核的候选");
        trace("finishReview", "完成");
        finished = true;
    }

    public synchronized void fail(String reason) {
        if (!finished && failure == null) failure = reason;
    }

    /** 仅用于模型工具协议纠正失败。供应商错误不能通过拆组放大。 */
    public synchronized void failInvalidOutput() {
        failGroup("模型输出无效，重试耗尽");
    }

    private void failGroup(String reason) {
        if (finished || failure != null) return;
        fail(reason);
        split = fullScan && group.targets().size() > 1 && calls > 0;
    }

    synchronized boolean shouldSplit() { return split; }

    synchronized void timeout() {
        fail("审查组超时");
        // 未归还的调用可能不响应中断，不能把它的槽位交给另一个组。
        if (inFlight) budget.stop("审查组超时");
    }

    public synchronized void stop(String reason) {
        if (!finished && failure == null) {
            fail(reason);
            budget.stop(reason);
        }
    }

    synchronized void close() {
        if (remaining() <= 0) timeout();
        if (inFlight) budget.stop("审查组结束时仍有在途请求");
        fail(budget.stopped() == null ? "未明确结束审查" : budget.stopped());
    }

    synchronized ReviewRun.GroupTrace result() {
        return new ReviewRun.GroupTrace(group.id(), calls, failure, List.copyOf(events));
    }

    synchronized List<Finding> findings() { return List.copyOf(verified); }
}
