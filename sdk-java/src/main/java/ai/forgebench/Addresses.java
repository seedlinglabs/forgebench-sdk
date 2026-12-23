package ai.forgebench;

import ai.forgebench.errors.BaseUrlRequiredException;
import ai.forgebench.errors.ControlUrlRequiredException;
import ai.forgebench.errors.FeatureNotOnDataPlaneException;
import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which of an app's two addresses a request goes to (FB-2193).
 *
 * <p>{@code baseUrl} is where the app talks: the data plane, for a workspace that has one. {@code controlUrl} is the
 * control plane, for the methods only it serves. The patterns mirror the server's route list
 * (packages/route-contract/routes.json); tests check every method against it.
 *
 * <p>The SDK asks {@code baseUrl} whether it is a data plane ({@code GET /health}, no key) only when the answer
 * changes what happens: before a control-plane or runs method, never for a model call. It asks only an address
 * that can be a plane: a plane's address is https (the control plane accepts no other, bar loopback in
 * development), and the hosted address is not one.
 */
final class Addresses {
    private static final String HOSTED_HOST = "api.forgebench.ai";
    // Agent runs and tasks: their prompts and results have no home on a plane, and must not go to the control plane.
    private static final Pattern NOT_ON_PLANE = Pattern.compile("^/v1/(runs|agents/[^/]+/(run|tasks))(/|$)");
    // Reading one run or task the control plane already holds. The request carries only its id, so it goes there.
    private static final Pattern HELD =
            Pattern.compile("^/v1/(runs/(?!pinned$)[^/]+|agents/(?!me/)[^/]+/tasks/[^/]+)$");
    private static final Pattern CONTROL = Pattern.compile(
            "^/v1/(agents|auth/keys|keys|deployments|audit|metering|environments|workflows|skills|voice)(/|$)");
    private static final Pattern HTTPS_HOST = Pattern.compile("^https://([^/:?#]+)", Pattern.CASE_INSENSITIVE);
    private static final Duration CHECK_TIMEOUT = Duration.ofSeconds(5);
    private static final Pattern HOSTED_URL =
            Pattern.compile("^https://api\\.forgebench\\.ai(:443)?/*$", Pattern.CASE_INSENSITIVE);
    private static final AtomicBoolean WARNED_HOSTED_DEFAULT = new AtomicBoolean();

    private final String baseUrl;
    private final String controlUrl; // null when the app has one address
    private final HttpClient client;
    private final Map<String, String> headers;
    /** Whether {@code baseUrl} is a data plane; null until it has answered. */
    private volatile Boolean plane;

    Addresses(String baseUrl, String controlUrl, HttpClient client, Map<String, String> headers) {
        this.baseUrl = withSlash(baseUrl);
        this.controlUrl = controlUrl == null || controlUrl.isEmpty() ? null : withSlash(controlUrl);
        this.client = client;
        this.headers = headers;
        Matcher https = HTTPS_HOST.matcher(this.baseUrl);
        if (!https.find() || https.group(1).equalsIgnoreCase(HOSTED_HOST) || this.baseUrl.equals(this.controlUrl)) {
            plane = false;
        }
    }

    /**
     * A control address with no base address would send prompts and the key to the hosted default. Refused, except
     * for the hosted address itself exported in the environment, which our docs tell people to do.
     */
    static void requireBaseUrl(String baseUrl, String argument, String fromEnv) {
        boolean passed = argument != null && !argument.isEmpty();
        String control = passed ? argument : fromEnv;
        if ((baseUrl != null && !baseUrl.isEmpty()) || control == null || control.isEmpty()) return;
        if (passed || !HOSTED_URL.matcher(control).matches()) {
            throw new BaseUrlRequiredException("A control-plane address is set without a base address, so model "
                    + "calls would go to the hosted default. Set baseUrl (or FORGEBENCH_BASE_URL) to your data plane, "
                    + "or to https://api.forgebench.ai if you have none; nothing was sent");
        }
        if (WARNED_HOSTED_DEFAULT.compareAndSet(false, true)) {
            System.getLogger("forgebench").log(System.Logger.Level.WARNING,
                    "forgebench: FORGEBENCH_CONTROL_URL is set and FORGEBENCH_BASE_URL is not, so model calls go to "
                            + "https://api.forgebench.ai. With a data plane, set FORGEBENCH_BASE_URL to it.");
        }
    }

    // A single trailing slash so paths join onto it as a directory.
    private static String withSlash(String url) {
        return url.replaceAll("/+$", "") + "/";
    }

    String baseUrl() {
        return baseUrl;
    }

    /** The URL (before any query) for {@code path}; throws, sending nothing, when a plane cannot serve it. */
    String resolve(String path) {
        String relative = path.replaceAll("^/+", "");
        String route = "/" + relative;
        boolean held = HELD.matcher(route).find();
        boolean notOnPlane = !held && NOT_ON_PLANE.matcher(route).find();
        boolean control = held || (!notOnPlane && CONTROL.matcher(route).find());
        if (control && controlUrl != null) return controlUrl + relative;
        if ((control || notOnPlane) && isPlane()) {
            if (notOnPlane) {
                throw new FeatureNotOnDataPlaneException(route
                        + " (agent runs and tasks) is not available on your own deployment yet; nothing was sent");
            }
            throw new ControlUrlRequiredException(route + " is served by the control plane, and "
                    + baseUrl.substring(0, baseUrl.length() - 1) + " is a data plane. Set controlUrl (or "
                    + "FORGEBENCH_CONTROL_URL) to your Forgebench control-plane address; nothing was sent");
        }
        return baseUrl + relative;
    }

    /**
     * No answer, a 429 or a 5xx leaves the address unknown: the call goes to {@code baseUrl} as it always did, and
     * the next one asks again. The check is advisory, so it never fails a call.
     */
    private boolean isPlane() {
        Boolean known = plane;
        if (known != null) return known;
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + "health")).timeout(CHECK_TIMEOUT);
            headers.forEach((name, value) -> {
                if (!name.equalsIgnoreCase("Authorization")) request.setHeader(name, value);
            });
            HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 429 || response.statusCode() >= 500) return false;
            boolean answer = false;
            try {
                JsonNode body = Json.READER.readTree(response.body());
                answer = body != null && body.path("own_data_plane").asBoolean(false);
            } catch (java.io.IOException notJson) {
                // some other server's page: not a plane
            }
            plane = answer;
            return answer;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }
}
