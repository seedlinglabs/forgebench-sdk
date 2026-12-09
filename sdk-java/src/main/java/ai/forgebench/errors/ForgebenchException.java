package ai.forgebench.errors;

/**
 * Base class for every error raised by the SDK.
 *
 * <p>Unchecked, so governed calls compose inside lambdas (a {@code serve()}
 * handler, a tool executor) without wrapping.
 */
public class ForgebenchException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private volatile String idempotencyKey;

    public ForgebenchException(String message) {
        super(message);
    }

    public ForgebenchException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * The {@code Idempotency-Key} the failed call sent (a chat call), else null.
     * A retry you make yourself should send it again
     * ({@code ChatCompletionRequest.builder().idempotencyKey(key)}), so the
     * control plane replays or refuses it instead of billing it twice.
     */
    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    /** Set by the SDK's transport on an error raised for a keyed call. */
    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }
}
