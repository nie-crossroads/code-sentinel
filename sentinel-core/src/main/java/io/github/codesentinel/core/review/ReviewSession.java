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
    private final List<ReviewRun.Event> events = new ArrayList<>();
    private final List<Finding> verified = new ArrayList<>();
    private Finding pending;
    private int calls;
    private boolean finished;
    private String failure;

    ReviewSession(ReviewGroup group, ReviewSnapshot snapshot, CodeAnalysis analysis,
                  CodeAnalyzer analyzer, RunBudget budget, LongSupplier clock) {
        this.group = group;
        this.snapshot = snapshot;
        this.analysis = analysis;
        this.analyzer = analyzer;
        this.budget = budget;
        this.clock = clock;
        deadline = clock.getAsLong() + group.budget().timeoutPerGroup().toNanos();
        verifier = new EvidenceVerifier(snapshot, analysis.evidence());
    }

    public ReviewGroup group() { return group; }
    public ReviewSnapshot snapshot() { return snapshot; }
    public CodeAnalysis analysis() { return analysis; }
    public synchronized boolean hasPending() { return pending != null; }
    public synchronized int remainingRequests() { return group.budget().maxRounds() - calls; }
    public synchronized boolean canRecheck() {
        return remainingRequests() >= 2 && budget.stopped() == null && remaining() > 0;
    }
    long remaining() { return deadline - clock.getAsLong(); }

    private void checkOpen() {
        if (remaining() <= 0) stop("审查组超时");
        if (finished || failure != null) throw new IllegalStateException("会话已关闭");
    }

    public synchronized void beginRequest() {
        checkOpen();
        if (calls >= group.budget().maxRounds()) {
            stop("工具轮数耗尽");
            throw new IllegalStateException(failure);
        }
        try {
            budget.begin();
        } catch (IllegalStateException stopped) {
            fail(budget.stopped());
            throw stopped;
        }
        calls++;
    }

    public void endRequest(Integer tokens, int fallbackCharge) {
        budget.end(tokens, fallbackCharge);
    }

    public synchronized void trace(String tool, String result) {
        if (!finished && failure == null) events.add(new ReviewRun.Event(tool, result));
    }

    synchronized void rule(Proposal proposal) {
        checkOpen();
        verified.add(verifier.verify(proposal, Finding.Source.RULE));
        trace("rule", "已核验");
    }

    public synchronized Finding submit(Proposal proposal) {
        checkOpen();
        if (pending != null) throw new IllegalArgumentException("请先复核上一条候选");
        pending = verifier.verify(proposal, Finding.Source.MODEL);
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
        if (pending != null) throw new IllegalArgumentException("存在未复核的候选");
        trace("finishReview", "完成");
        finished = true;
    }

    public synchronized void fail(String reason) {
        if (!finished && failure == null) failure = reason;
    }

    public synchronized void stop(String reason) {
        if (!finished && failure == null) {
            fail(reason);
            budget.stop(reason);
        }
    }

    synchronized void close() {
        if (remaining() <= 0) stop("审查组超时");
        fail(budget.stopped() == null ? "未明确结束审查" : budget.stopped());
    }

    synchronized ReviewRun.GroupTrace result() {
        return new ReviewRun.GroupTrace(group.id(), calls, failure, List.copyOf(events));
    }

    synchronized List<Finding> findings() { return List.copyOf(verified); }
}
