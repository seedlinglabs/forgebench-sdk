package ai.forgebench.errors;

/** A control-plane method was called on a data plane without {@code controlUrl}. The call was not sent. */
public class ControlUrlRequiredException extends ForgebenchException {
    private static final long serialVersionUID = 1L;

    public ControlUrlRequiredException(String message) {
        super(message);
    }
}
