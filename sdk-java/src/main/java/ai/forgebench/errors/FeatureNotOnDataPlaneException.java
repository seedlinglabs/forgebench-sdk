package ai.forgebench.errors;

/**
 * A method that a workspace with a data plane does not have: a pinned run or a one-answer agent run, and agent runs or
 * tasks while its deployment does not list them. Those may need to be turned on there, and the app restarted
 * afterwards. The call was not sent.
 */
public class FeatureNotOnDataPlaneException extends ForgebenchException {
    private static final long serialVersionUID = 1L;

    public FeatureNotOnDataPlaneException(String message) {
        super(message);
    }

    public String getCode() {
        return "feature_not_on_data_plane";
    }
}
