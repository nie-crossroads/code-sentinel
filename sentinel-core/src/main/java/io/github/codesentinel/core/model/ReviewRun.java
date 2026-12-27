package io.github.codesentinel.core.model;

import java.util.List;

/** 轨迹只保存固定事件名和处理结果，不保存参数、工具正文和对话。 */
public record ReviewRun(ReviewReport report, Usage usage, List<GroupTrace> groups) {
    public record Usage(int requests, int peak, long knownTokens, int unknownRequests,
                        int inFlightAtStop, long lateTokens, int outstanding, String stopReason) {}
    public record Event(String tool, String result) {}
    public record GroupTrace(String id, int requests, String reason, List<Event> events) {}
}
