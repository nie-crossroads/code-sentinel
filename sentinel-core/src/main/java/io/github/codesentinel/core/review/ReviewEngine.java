package io.github.codesentinel.core.review;

import io.github.codesentinel.core.model.*;
import io.github.codesentinel.core.port.CodeAnalyzer;
import io.github.codesentinel.core.port.GroupReviewer;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

import static io.github.codesentinel.core.model.ReviewSnapshot.Selection.INCLUDED;

/** 每个调度槽最多一个组、一次同步模型调用。外层计时器也能终止未响应中断的组。 */
public final class ReviewEngine {
    private final CodeAnalyzer analyzer;
    private final GroupReviewer reviewer;
    private final LongSupplier clock;

    public ReviewEngine(CodeAnalyzer analyzer, GroupReviewer reviewer) {
        this(analyzer, reviewer, System::nanoTime);
    }

    public ReviewEngine(CodeAnalyzer analyzer, GroupReviewer reviewer, LongSupplier clock) {
        this.analyzer = analyzer;
        this.reviewer = reviewer;
        this.clock = clock;
    }

    public ReviewRun review(ReviewPlan plan) {
        if (plan.request().preview()) throw new IllegalArgumentException("预览不能执行审查");
        var snapshot = plan.snapshot();
        var budget = new RunBudget(plan.request().budget().maxTokens());
        var analysis = plan.count(INCLUDED) == 0 ? new CodeAnalysis(snapshot.id(), List.of(), List.of(), Map.of())
                : analyzer.analyze(snapshot);
        var groups = new GroupPlanner().plan(plan, analysis);
        boolean fullScan = plan.request().scope() == ReviewRequest.Scope.FULL;
        var byGroup = new HashMap<>(analysis.byGroup(snapshot, groups));
        var sessions = new LinkedHashMap<String, ReviewSession>();
        var waiting = new ArrayDeque<ReviewGroup>();
        var owners = new HashMap<String, String>();
        for (var group : groups) {
            var targets = new TreeSet<>(group.targets());
            targets.removeAll(analysis.failures().keySet());
            if (targets.isEmpty()) continue;
            targets.forEach(path -> owners.put(path, group.id()));
            waiting.add(new ReviewGroup(group.id(), targets, group.context(), group.rules(), group.budget()));
        }
        var pool = Executors.newVirtualThreadPerTaskExecutor();
        var completions = new ExecutorCompletionService<Void>(pool);
        var active = new HashMap<Future<Void>, ReviewSession>();
        try {
            while (!active.isEmpty() || !waiting.isEmpty() && budget.stopped() == null) {
                while (!waiting.isEmpty() && active.size() < plan.request().budget().concurrency()
                        && budget.stopped() == null) {
                    var group = waiting.remove();
                    var session = session(snapshot, group, byGroup.remove(group.id()), analysis, budget, fullScan);
                    sessions.put(group.id(), session);
                    active.put(completions.submit(() -> execute(session), null), session);
                }
                if (active.isEmpty()) break;
                long wait = active.values().stream().mapToLong(ReviewSession::remaining).min().orElseThrow();
                var done = completions.poll(Math.max(0, wait), TimeUnit.NANOSECONDS);
                // 已取消的超时组也可能迟到，不能重复调度。
                var completed = done == null ? null : active.remove(done);
                if (completed != null && completed.shouldSplit() && budget.stopped() == null) {
                    enqueueSingles(completed, waiting, owners, byGroup);
                }
                active.entrySet().removeIf(entry -> {
                    if (entry.getValue().remaining() > 0) return false;
                    entry.getValue().timeout();
                    entry.getKey().cancel(true);
                    return true;
                });
            }
        } catch (InterruptedException cancelled) {
            budget.stop("审查已取消");
            active.values().forEach(s -> s.fail("审查已取消"));
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
        }
        var traces = new ArrayList<ReviewRun.GroupTrace>();
        var findings = new ArrayList<Finding>();
        var reasons = new HashMap<String, String>();
        for (var session : sessions.values()) {
            var trace = session.result();
            traces.add(trace);
            findings.addAll(session.findings());
            if (trace.reason() != null) reasons.put(trace.id(), trace.reason());
        }
        for (var group : waiting) {
            traces.add(new ReviewRun.GroupTrace(group.id(), 0, budget.stopped(), List.of()));
            reasons.put(group.id(), budget.stopped());
        }
        var degraded = new TreeMap<String, Set<String>>();
        for (var e : analysis.evidence()) {
            if (e.reason() != CodeEvidence.Reason.NONE) {
                degraded.computeIfAbsent(e.path(), p -> new TreeSet<>()).add(e.reason().name());
            }
        }
        var files = new ArrayList<FileOutcome>();
        for (var change : snapshot.changes()) {
            String path = change.path();
            String group = owners.get(path);
            String reason = change.selection() == INCLUDED
                    ? analysis.failures().getOrDefault(path, reasons.get(group)) : change.reason();
            var status = change.selection() == ReviewSnapshot.Selection.SKIPPED ? FileOutcome.Status.SKIPPED
                    : reason != null ? FileOutcome.Status.FAILED : FileOutcome.Status.REVIEWED;
            files.add(new FileOutcome(path, status, reason, group,
                    degraded.containsKey(path) ? String.join(", ", degraded.get(path)) : null));
        }
        var usage = budget.usage();
        var report = new ReviewReport(UUID.randomUUID().toString(), plan.request(), snapshot.id(), null, files,
                EvidenceVerifier.merge(findings), usage.unknownRequests() + usage.outstanding() == 0 ? usage.knownTokens() : null);
        return new ReviewRun(report, usage, List.copyOf(traces));
    }

    /** 单文件补审入队尾，共享全局预算。保留父组轨迹和已复核发现，只有子组决定文件终态。 */
    private static void enqueueSingles(ReviewSession parent, Queue<ReviewGroup> waiting,
                                       Map<String, String> owners, Map<String, List<CodeEvidence>> byGroup) {
        var group = parent.group();
        int index = 0;
        for (String target : new TreeSet<>(group.targets())) {
            // 只授予原组内与该文件直接关联的上下文。其他目标既不可读，也不可作为发现位置。
            var context = new TreeSet<String>();
            for (var link : parent.analysis().links()) {
                if (target.equals(link.from())) context.add(link.to());
                if (target.equals(link.to())) context.add(link.from());
            }
            context.remove(target);
            String id = group.id() + "-retry-" + ++index;
            waiting.add(new ReviewGroup(id, Set.of(target), context, group.rules(), group.budget()));
            byGroup.put(id, parent.analysis().evidence());
            owners.put(target, id);
        }
    }

    private ReviewSession session(ReviewSnapshot snapshot, ReviewGroup group, List<CodeEvidence> evidence,
                                  CodeAnalysis analysis, RunBudget budget, boolean fullScan) {
        var changes = snapshot.changes().stream().filter(c -> group.targets().contains(c.path())).toList();
        var reader = snapshot.readerFor(group);
        var limited = new ReviewSnapshot(snapshot.id(), snapshot.base(), snapshot.target(), changes, reader);
        var paths = new HashSet<>(group.targets());
        paths.addAll(group.context());
        changes.forEach(c -> { if (c.oldPath() != null) paths.add(c.oldPath()); });
        var items = evidence.stream().filter(e -> paths.contains(e.path()) && FileSelector.exclusion(e.path()) == null).toList();
        var links = analysis.links().stream().filter(l -> paths.contains(l.from()) && paths.contains(l.to())).toList();
        return new ReviewSession(group, limited, new CodeAnalysis(snapshot.id(), items, links, Map.of()),
                analyzer, budget, clock, fullScan);
    }

    private void execute(ReviewSession session) {
        try {
            var targets = session.group().targets();
            var items = session.analysis().evidence().stream().filter(e -> targets.contains(e.path())).toList();
            for (var proposal : analyzer.candidates(items)) session.rule(proposal);
            reviewer.review(session);
        } catch (Exception | LinkageError error) {
            // 供应商异常可能携带请求正文，绝不复制到报告。
            if (session.remaining() <= 0) session.timeout();
            else session.fail("模型调用或审查流程异常");
        } finally {
            session.close();
        }
    }
}
