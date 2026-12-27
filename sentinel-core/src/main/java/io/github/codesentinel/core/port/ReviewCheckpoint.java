package io.github.codesentinel.core.port;

import io.github.codesentinel.core.model.Finding;
import io.github.codesentinel.core.model.ReviewRun;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** 恢复由调度线程负责。准入和组完成时的保存由预算锁串行化，存储端不可回调会话。 */
public interface ReviewCheckpoint {
    record Completed(Set<String> targets, Set<String> context, ReviewRun.GroupTrace trace,
                     List<Finding> findings, boolean split) {
        public Completed {
            targets = Set.copyOf(targets);
            context = Set.copyOf(context);
            findings = List.copyOf(findings);
            if ((trace.reason() != null) != split || split && targets.size() < 2
                    || !split && (trace.events().isEmpty() || !"finishReview".equals(trace.events().getLast().tool()))) {
                throw new IllegalArgumentException("断点组尚未完成");
            }
        }
    }

    record State(String snapshotId, Map<String, Completed> completed,
                 Map<String, Map<String, ReviewRun.Cost>> costs, int peak, long lateTokens) {
        public State {
            completed = Map.copyOf(completed);
            costs = Map.copyOf(costs);
        }
    }

    State restore();
    void save(State state);
}
