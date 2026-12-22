package ai.forgebench.errors;

/** {@code controlUrl} was given without {@code baseUrl}, so model calls would go to the hosted default. */
public class BaseUrlRequiredException extends ForgebenchException {
    public BaseUrlRequiredException(String message) {
        super(message);
    }
}
