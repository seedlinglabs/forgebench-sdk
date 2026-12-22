package ai.forgebench.errors;

/** A method (agent runs, agent tasks) that a workspace with a data plane does not have. The call was not sent. */
public class FeatureNotOnDataPlaneException extends ForgebenchException {
    private static final long serialVersionUID = 1L;

    public FeatureNotOnDataPlaneException(String message) {
        super(message);
    }

    public String getCode() {
        return "feature_not_on_data_plane";
    }
}
