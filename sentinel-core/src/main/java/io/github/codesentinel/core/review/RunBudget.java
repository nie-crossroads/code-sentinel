package io.github.codesentinel.core.review;

import io.github.codesentinel.core.model.ReviewRun;

/** 请求准入与记账共用一把锁。停止时已发送的请求仍可能计费。 */
final class RunBudget {
    private final long limit;
    private int requests, active, peak, unknown, inFlightAtStop;
    private long known, late, charged;
    private String stopReason;

    RunBudget(long limit) { this.limit = limit; }

    synchronized void begin() {
        if (stopReason != null) throw new IllegalStateException(stopReason);
        requests++;
        peak = Math.max(peak, ++active);
    }

    synchronized void end(Integer tokens, int fallbackCharge) {
        active--;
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

    synchronized ReviewRun.Usage usage() {
        return new ReviewRun.Usage(requests, peak, known, unknown, inFlightAtStop, late, active, stopReason);
    }
}
