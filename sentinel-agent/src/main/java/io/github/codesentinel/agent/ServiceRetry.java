package io.github.codesentinel.agent;

import io.github.codesentinel.core.review.ReviewSession;

import java.util.concurrent.TimeUnit;

/** 整组（包括全部分片）共用有限重试次数。等待发生在请求结算后，不占用在途名额。 */
final class ServiceRetry {
    private int retries;

    boolean await(ReviewSession session, ModelFailure failure) {
        if (retries >= 2) {
            session.stop(failure.getMessage());
            return false;
        }
        long millis = Math.max(150L << retries, failure.retryAfterMillis());
        if (millis > 5000) {
            session.stop("模型服务等待时间超过重试上限");
            return false;
        }
        if (session.remainingRequests() <= 0 || TimeUnit.MILLISECONDS.toNanos(millis) >= session.remaining()) {
            session.fail("模型服务暂时不可用，本组剩余时间或轮数不足以重试");
            return false;
        }
        session.trace("serviceRetry", "暂时故障，第 " + ++retries + " 次退避 " + millis + " ms");
        try {
            Thread.sleep(millis);
            return true; // beginRequest 会再次检查总预算、取消状态、轮数和时间。
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            session.stop("模型重试已取消");
            return false;
        }
    }
}
