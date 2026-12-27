package io.github.codesentinel.agent;

/** 只接受适配器生成的诊断，禁止传播 HTTP 正文。 */
final class ModelFailure extends RuntimeException {
    enum Kind { PERMANENT, TEMPORARY, MALFORMED }
    private final Kind kind;
    private final long retryAfterMillis;

    ModelFailure(String message, boolean retryable) {
        this(message, retryable ? Kind.TEMPORARY : Kind.PERMANENT, 0);
    }

    ModelFailure(String message, Kind kind, long retryAfterMillis) {
        super(message);
        this.kind = kind;
        this.retryAfterMillis = retryAfterMillis;
    }

    Kind kind() { return kind; }
    long retryAfterMillis() { return retryAfterMillis; }
}
