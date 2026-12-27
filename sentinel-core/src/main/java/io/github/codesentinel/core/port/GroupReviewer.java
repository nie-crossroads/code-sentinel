package io.github.codesentinel.core.port;

import io.github.codesentinel.core.review.ReviewSession;

@FunctionalInterface
public interface GroupReviewer {
    /** 只有显式调用 session.finish() 才表示本组完整结束。 */
    void review(ReviewSession session) throws Exception;
}
