package io.agentstudio.eval.error;

/**
 * Controlled domain/HTTP error carrying an explicit status code and safe user-facing message.
 * Never embeds raw stack traces, JDBC details, or credentials.
 */
public class EvalApiException extends RuntimeException {
    private final int status;
    private final String code;

    public EvalApiException(int status, String detail) {
        this(status, null, detail);
    }

    public EvalApiException(int status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    public String code() {
        return code;
    }

    public int status() {
        return status;
    }
}
