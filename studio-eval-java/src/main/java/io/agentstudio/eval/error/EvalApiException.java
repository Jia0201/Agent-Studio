package io.agentstudio.eval.error;

/**
 * Controlled domain/HTTP error carrying an explicit status code and safe user-facing message.
 * Never embeds raw stack traces, JDBC details, or credentials.
 */
public class EvalApiException extends RuntimeException {
    private final int status;

    public EvalApiException(int status, String detail) {
        super(detail);
        this.status = status;
    }

    public int status() {
        return status;
    }
}
