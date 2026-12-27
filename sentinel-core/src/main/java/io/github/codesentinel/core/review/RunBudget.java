package io.github.codesentinel.core.review;

import io.github.codesentinel.core.model.ReviewRun;
import io.github.codesentinel.core.model.ReviewRun.Cost;
import io.github.codesentinel.core.port.ReviewCheckpoint;

import java.util.*;

/** 请求准入与记账共用一把锁。停止时已发送的请求仍可能计费。 */
final class RunBudget {
    private static final String WRITE_FAILURE = "断点写入失败";
    private record Pending(String phase, int charge) {}

    private final long limit;
    private final ReviewCheckpoint checkpoint;
    private final String snapshotId;
    private Map<String, ReviewCheckpoint.Completed> completed;
    private boolean sealed;
    private int requests, active, peak, unknown, inFlightAtStop;
    private long known, late, charged;
    private String stopReason;
    private final Map<String, Map<String, Cost>> costs = new LinkedHashMap<>();
    private final Map<String, Pending> pending = new HashMap<>();
    private int priorRequests, reusedGroups;

    RunBudget(long limit, ReviewCheckpoint.State previous, ReviewCheckpoint checkpoint, String snapshotId) {
        this.limit = limit;
        this.checkpoint = checkpoint;
        this.snapshotId = snapshotId;
        completed = previous == null ? Map.of() : previous.completed();
        if (previous == null) return;
        peak = previous.peak();
        late = previous.lateTokens();
        previous.costs().forEach((id, phases) -> {
            costs.put(id, new TreeMap<>(phases));
            for (var cost : phases.values()) {
                known = Math.addExact(known, cost.knownTokens());
                unknown = Math.addExact(unknown, cost.unknownRequests());
                charged = Math.addExact(charged, cost.chargedTokens());
                requests = Math.addExact(requests, cost.requests());
            }
        });
        priorRequests = requests;
        reusedGroups = (int) previous.completed().values().stream().filter(g -> !g.split()).count();
        if (charged >= limit) stop("总 Token 预算耗尽");
    }

    synchronized void begin(String group, String phase, int fallbackCharge) {
        if (stopReason != null) throw new IllegalStateException(stopReason);
        if (sealed) throw new IllegalStateException("审查已结束");
        if (!Set.of("review", "verify", "recheck", "retry").contains(phase)) {
            throw new IllegalArgumentException("未知计费阶段");
        }
        // 发出前记录本次预扣。即使第一个组尚未完成就崩溃，续扫也不会丢失整组用量。
        pending.put(group, new Pending(phase, Math.max(1, fallbackCharge)));
        if (!persist()) {
            pending.remove(group);
            throw new IllegalStateException(stopReason);
        }
        requests++;
        peak = Math.max(peak, ++active);
    }

    synchronized void end(String group, String phase, Integer tokens, int fallbackCharge) {
        if (sealed) return;
        active--;
        pending.remove(group);
        boolean missing = tokens == null || tokens <= 0;
        long debit = missing ? Math.max(1, fallbackCharge) : tokens;
        costs.computeIfAbsent(group, key -> new TreeMap<>()).merge(phase,
                new Cost(1, missing ? 0 : tokens, missing ? 1 : 0, debit), Cost::plus);
        if (tokens == null || tokens <= 0) {
            unknown++;
            charged += Math.max(1, fallbackCharge);
        } else {
            known += tokens;
            charged += tokens;
            if (stopReason != null) late += tokens;
        }
        if (charged >= limit) stop("总 Token 预算耗尽");
    }

    synchronized void stop(String reason) {
        if (stopReason == null) {
            stopReason = reason;
            inFlightAtStop = active;
        }
    }

    synchronized String stopped() { return stopReason; }

    synchronized void save(Map<String, ReviewCheckpoint.Completed> saved) {
        completed = Map.copyOf(saved);
        persist();
    }

    private boolean persist() {
        if (checkpoint == null) return true;
        if (WRITE_FAILURE.equals(stopReason)) return false;
        try {
            checkpoint.save(snapshot());
            return true;
        } catch (RuntimeException failed) {
            // 原子替换失败时保留最近的完整断点。不得泄露底层路径或丢弃已核验的结果。
            if (stopReason == null) inFlightAtStop = active;
            stopReason = WRITE_FAILURE;
            return false;
        }
    }

    private ReviewCheckpoint.State snapshot() {
        var copy = new TreeMap<String, Map<String, Cost>>();
        costs.forEach((group, phases) -> copy.put(group, Map.copyOf(phases)));
        // 崩溃恢复时上轮在途请求无法再结算。仅在断点副本中按未知用量预扣，后续快照覆盖它。
        pending.forEach((group, request) -> {
            var phases = new TreeMap<>(copy.getOrDefault(group, Map.of()));
            phases.merge(request.phase(), new Cost(1, 0, 1, request.charge()), Cost::plus);
            copy.put(group, Map.copyOf(phases));
        });
        return new ReviewCheckpoint.State(snapshotId, completed, copy, Math.max(peak, pending.size()), late);
    }

    /** 最终断点、组轨迹与总用量取同一时刻的账。迟到的响应不能再改写其中一份。 */
    synchronized ReviewRun.Usage seal(Map<String, ReviewCheckpoint.Completed> saved) {
        sealed = true;
        if (checkpoint != null) save(saved);
        // 本轮在途数单列为 outstanding，续扫时才转入 unknownRequests，两者均保留预扣。
        pending.forEach((group, request) -> {
            costs.computeIfAbsent(group, key -> new TreeMap<>()).merge(request.phase(),
                    new Cost(1, 0, 0, request.charge()), Cost::plus);
            charged += request.charge();
        });
        pending.clear();
        var phases = new TreeMap<String, Cost>();
        costs.values().forEach(group -> group.forEach((name, cost) -> phases.merge(name, cost, Cost::plus)));
        return new ReviewRun.Usage(requests, peak, known, unknown, inFlightAtStop, late, active, stopReason,
                priorRequests, reusedGroups, charged, Collections.unmodifiableMap(phases));
    }

    synchronized ReviewRun.GroupTrace measure(ReviewRun.GroupTrace trace, boolean reused) {
        var phases = Map.copyOf(costs.getOrDefault(trace.id(), Map.of()));
        int count = phases.values().stream().mapToInt(Cost::requests).sum() + (pending.containsKey(trace.id()) ? 1 : 0);
        return new ReviewRun.GroupTrace(trace.id(), count, trace.reason(), trace.events(), phases, reused);
    }
}
