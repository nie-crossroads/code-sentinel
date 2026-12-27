package io.github.codesentinel.agent;

/** 只接受适配器生成的诊断，禁止传播 HTTP 正文。 */
final class ModelFailure extends RuntimeException {
    private final boolean retryable;

    ModelFailure(String message, boolean retryable) {
        super(message);
        this.retryable = retryable;
    }

    boolean retryable() { return retryable; }
}
