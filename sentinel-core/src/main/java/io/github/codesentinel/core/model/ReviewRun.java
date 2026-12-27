package io.github.codesentinel.core.model;

import java.util.List;
import java.util.Map;

/** 轨迹只保存固定事件名和处理结果，不保存参数、工具正文和对话。 */
public record ReviewRun(ReviewReport report, Usage usage, List<GroupTrace> groups) {
    public record Usage(int requests, int peak, long knownTokens, int unknownRequests,
                        int inFlightAtStop, long lateTokens, int outstanding, String stopReason,
                        Integer priorRequests, Integer reusedGroups, Long chargedTokens, Map<String, Cost> phases) {
        /** v1 历史 JSON 没有分阶段账本，仅为本轮扩展字段提供缺省值。 */
        public Usage {
            if (priorRequests == null) priorRequests = 0;
            if (reusedGroups == null) reusedGroups = 0;
            if (chargedTokens == null) chargedTokens = knownTokens;
            phases = phases == null ? Map.of() : Map.copyOf(phases);
        }

        public Usage(int requests, int peak, long knownTokens, int unknownRequests, int inFlightAtStop,
                     long lateTokens, int outstanding, String stopReason) {
            this(requests, peak, knownTokens, unknownRequests, inFlightAtStop, lateTokens, outstanding,
                    stopReason, 0, 0, knownTokens, Map.of());
        }
    }

    /** 未上报用量的调用只计入预算，不能把估算值当作供应商用量。 */
    public record Cost(int requests, long knownTokens, int unknownRequests, long chargedTokens) {
        public Cost {
            if (requests < 0 || knownTokens < 0 || unknownRequests < 0 || unknownRequests > requests
                    || chargedTokens < knownTokens) throw new IllegalArgumentException("请求计量无效");
        }

        public Cost plus(Cost other) {
            return new Cost(Math.addExact(requests, other.requests), Math.addExact(knownTokens, other.knownTokens),
                    Math.addExact(unknownRequests, other.unknownRequests), Math.addExact(chargedTokens, other.chargedTokens));
        }
    }
    public record Event(String tool, String result) {}
    public record GroupTrace(String id, int requests, String reason, List<Event> events,
                             Map<String, Cost> phases, Boolean reused) {
        public GroupTrace {
            events = List.copyOf(events);
            phases = phases == null ? Map.of() : Map.copyOf(phases);
            if (reused == null) reused = false;
        }

        public GroupTrace(String id, int requests, String reason, List<Event> events) {
            this(id, requests, reason, events, Map.of(), false);
        }
    }
}
