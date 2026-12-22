package ai.forgebench.errors;

import java.util.Map;

/**
 * 403 {@code workspace_on_data_plane}: the control plane refused data for a workspace with its own data plane.
 * Point {@code baseUrl} at {@link #getDataPlaneOrigin()}; the SDK never resends the call there itself.
 */
public class WorkspaceOnDataPlaneException extends PermissionDeniedException {
    private static final long serialVersionUID = 1L;

    public WorkspaceOnDataPlaneException(String message, int statusCode, String code, Object body, String requestId) {
        super(message, statusCode, code, body, requestId);
    }

    /** The data plane's address, or null if the control plane has none to give. */
    public String getDataPlaneOrigin() {
        if (!(getBody() instanceof Map)) return null;
        Map<?, ?> body = (Map<?, ?>) getBody();
        for (Object where : new Object[] {body.get("detail"), body.get("error"), body}) {
            if (where instanceof Map && ((Map<?, ?>) where).get("data_plane_origin") instanceof String) {
                return (String) ((Map<?, ?>) where).get("data_plane_origin");
            }
        }
        return null;
    }
}
