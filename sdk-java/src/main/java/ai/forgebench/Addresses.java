package ai.forgebench;

import ai.forgebench.errors.ApiException;
import ai.forgebench.errors.BaseUrlRequiredException;
import ai.forgebench.errors.ControlUrlRequiredException;
import ai.forgebench.errors.FeatureNotOnDataPlaneException;
import ai.forgebench.errors.NotFoundException;
import ai.forgebench.errors.PermissionDeniedException;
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
 * changes what happens: before a control-plane, runs or task method, never for a model call. It asks only an
 * address that can be a plane: a plane's address is https (the control plane accepts no other, bar loopback in
 * development), and the hosted address is not one.
 *
 * <p>The same answer lists the plane's features. A plane that lists {@code agent_tasks} is sent tasks, and one that
 * lists {@code agent_runs} is sent runs; any other is not.
 */
final class Addresses {
    private static final String HOSTED_HOST = "api.forgebench.ai";
    // Agent runs and tasks: their prompts and results must not go to the control plane from a plane workspace.
    private static final Pattern NOT_ON_PLANE = Pattern.compile("^/v1/(runs|agents/[^/]+/(run|tasks))(/|$)");
    // Reading one run or task the control plane already holds. The request carries only its id, so it goes there.
    private static final Pattern HELD =
            Pattern.compile("^/v1/(runs/(?!pinned$)[^/]+|agents/(?!me/)[^/]+/tasks/[^/]+)$");
    private static final Pattern TASK = Pattern.compile("^/v1/agents/[^/]+/tasks(/|$)");
    // A run to create or read. A pinned run and the one-answer agent run have no side on a plane.
    private static final Pattern RUN = Pattern.compile("^/v1/runs(/(?!pinned$)[^/]+)?$");
    private static final Pattern CONTROL = Pattern.compile(
            "^/v1/(agents|auth/keys|keys|deployments|audit|metering|environments|workflows|skills|voice)(/|$)");
    private static final Pattern HTTPS_HOST = Pattern.compile("^https://([^/:?#]+)", Pattern.CASE_INSENSITIVE);
    private static final Duration CHECK_TIMEOUT = Duration.ofSeconds(5);
    /** How long after a refused or unreadable answer (no 429, 5xx or 200 with a JSON object) it is asked again. */
    private static final Duration ASK_AGAIN = Duration.ofSeconds(60);
    private static final Pattern HOSTED_URL =
            Pattern.compile("^https://api\\.forgebench\\.ai(:443)?/*$", Pattern.CASE_INSENSITIVE);
    private static final AtomicBoolean WARNED_HOSTED_DEFAULT = new AtomicBoolean();

    private final String baseUrl;
    private final String controlUrl; // null when the app has one address
    private final HttpClient client;
    private final Map<String, String> headers;
    /** Whether {@code baseUrl} is a data plane; null until it has answered. */
    private volatile Boolean plane;
    /** Whether that plane lists {@code agent_tasks}, and {@code agent_runs}. */
    private volatile boolean agentTasks;
    private volatile boolean agentRuns;
    volatile long askAfter = System.nanoTime(); // compared by difference, as nanoTime asks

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
        return resolve(path, false);
    }

    /**
     * As {@link #resolve(String)}; a call whose address gave no answer goes to {@code baseUrl}.
     * {@code fromControl}: the plane does not hold this run or task, so it is read from the control plane.
     */
    String resolve(String path, boolean fromControl) {
        String relative = path.replaceAll("^/+", "");
        String route = "/" + relative;
        // A plane that lists the feature is asked for a run or task, a read included, so these ask what the address is
        // first.
        boolean feature = !fromControl && (TASK.matcher(route).find() || RUN.matcher(route).find());
        Boolean answer = feature ? isPlane() : null;
        if (Boolean.TRUE.equals(answer) && listed(route)) return baseUrl + relative;
        boolean held = HELD.matcher(route).find();
        boolean notOnPlane = !held && NOT_ON_PLANE.matcher(route).find();
        boolean control = held || (!notOnPlane && CONTROL.matcher(route).find());
        // Which side holds a run or task depends on the address: while that is unknown, the read stays off the control
        // plane.
        boolean unknown = feature && held && answer == null;
        if (control && controlUrl != null && !unknown) return controlUrl + relative;
        // Asked once per call: an address that did not answer is not asked again for the same request.
        if ((control || notOnPlane) && Boolean.TRUE.equals(feature ? answer : isPlane())) {
            if (notOnPlane) {
                String turnOn = ". Agent tasks, and runs made with runs().create, may need to be turned on there first, "
                        + "and this app restarted afterwards";
                throw new FeatureNotOnDataPlaneException(route
                        + " (agent runs and tasks) is not available on your own deployment yet; nothing was sent"
                        + (TASK.matcher(route).find() || RUN.matcher(route).find() ? turnOn : ""));
            }
            throw new ControlUrlRequiredException(route + " is served by the control plane, and "
                    + baseUrl.substring(0, baseUrl.length() - 1) + " is a data plane. Set controlUrl (or "
                    + "FORGEBENCH_CONTROL_URL) to your Forgebench control-plane address; nothing was sent");
        }
        return baseUrl + relative;
    }

    /** Whether the plane lists the feature a task or run {@code route} needs. */
    private boolean listed(String route) {
        return TASK.matcher(route).find() ? agentTasks : RUN.matcher(route).find() && agentRuns;
    }

    /**
     * Whether to read a run or task from the control plane too, after {@code baseUrl} refused it: it was made before the
     * workspace moved, so the plane does not hold it, or the plane serves the feature to other workspaces only.
     * Decided by where the read was sent ({@code sentTo}): what is known about the address may have changed since.
     */
    boolean readsFromControl(String method, String path, URI sentTo, ApiException refusal) {
        String relative = path.replaceAll("^/+", "");
        String route = "/" + relative;
        if (!"GET".equals(method) || controlUrl == null || controlUrl.equals(baseUrl)) return false;
        if (!HELD.matcher(route).find()) return false;
        if (!sentTo.toString().split("\\?", 2)[0].equals(baseUrl + relative)) return false;
        return refusal instanceof NotFoundException || (refusal instanceof PermissionDeniedException
                && "feature_not_on_data_plane".equals(refusal.getCode()));
    }

    /**
     * Only a 200 with a JSON object says what the address is: until one comes it is unknown (null) and the call goes
     * to {@code baseUrl}. No answer, a 429 or a 5xx is asked again next time; anything else, a login page included,
     * after {@code ASK_AGAIN}. The check is advisory, so it never fails a call.
     */
    private Boolean isPlane() {
        Boolean known = plane;
        if (known != null) return known;
        if (System.nanoTime() - askAfter < 0) return null;
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + "health")).timeout(CHECK_TIMEOUT);
            headers.forEach((name, value) -> {
                if (!name.equalsIgnoreCase("Authorization")) request.setHeader(name, value);
            });
            HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 429 || response.statusCode() >= 500) return null;
            JsonNode body = null;
            if (response.statusCode() == 200) {
                try {
                    body = Json.READER.readTree(response.body());
                } catch (java.io.IOException notJson) {
                    // a login page, say: asked again like a refusal
                }
            }
            if (body == null || !body.isObject()) {
                askAfter = System.nanoTime() + ASK_AGAIN.toNanos();
                return null;
            }
            boolean answer = body.path("own_data_plane").asBoolean(false);
            boolean tasks = false;
            boolean runs = false;
            if (answer && body.path("features").isArray()) {
                for (JsonNode feature : body.path("features")) {
                    tasks |= "agent_tasks".equals(feature.asText());
                    runs |= "agent_runs".equals(feature.asText());
                }
            }
            agentTasks = tasks; // before plane, which is what other threads read to decide whether the answer is in
            agentRuns = runs;
            plane = answer;
            return answer;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }
}
