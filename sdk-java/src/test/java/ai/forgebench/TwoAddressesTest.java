package ai.forgebench;

import ai.forgebench.errors.BaseUrlRequiredException;
import ai.forgebench.errors.ControlUrlRequiredException;
import ai.forgebench.errors.FeatureNotOnDataPlaneException;
import ai.forgebench.errors.PermissionDeniedException;
import ai.forgebench.errors.WorkspaceOnDataPlaneException;
import ai.forgebench.tracing.ObservationType;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An app with a data plane has two addresses (FB-2193): baseUrl (the plane) and controlUrl. */
class TwoAddressesTest {
    private static final String PLANE = "https://plane.internal.test";
    private static final String CONTROL = "https://control.test";

    private final FakeHttpClient http = new FakeHttpClient();

    private Forgebench.Builder builder(Map<String, String> env) {
        return Forgebench.builder().env(env::get).apiKey("sk_test").httpClient(http).maxRetries(0);
    }

    private Forgebench.Builder builder() {
        return builder(Map.of("FORGEBENCH_TRACING_ENABLED", "false"));
    }

    private static ChatCompletionRequest chat() {
        return ChatCompletionRequest.builder().model("m").addMessage(ChatMessage.user("hi")).build();
    }

    private static void ignoringTheStubReply(Runnable call) {
        try {
            call.run();
        } catch (ControlUrlRequiredException | FeatureNotOnDataPlaneException e) {
            throw e;
        } catch (RuntimeException e) {
            // the empty reply need not parse; the request is what is checked
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void controlMethodsUseControlUrlAndTheRestUseBaseUrl(boolean fromEnv) {
        Forgebench client = fromEnv
                ? Forgebench.builder().env(Map.of("FORGEBENCH_API_KEY", "sk_env", "FORGEBENCH_BASE_URL", PLANE,
                        "FORGEBENCH_CONTROL_URL", CONTROL, "FORGEBENCH_TRACING_ENABLED", "false")::get)
                        .httpClient(http).build()
                : builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        client.environments().list();
        ignoringTheStubReply(() -> client.voice().policy().get());
        ignoringTheStubReply(() -> client.chat().completions().create(chat()));
        ignoringTheStubReply(() -> client.agentTools().list());
        ignoringTheStubReply(client::whoami);
        assertEquals(List.of(
                "GET control.test/v1/environments",
                "GET control.test/v1/voice/policy",
                "POST plane.internal.test/v1/chat/completions",
                "GET plane.internal.test/v1/agent-tools",
                "GET plane.internal.test/v1/auth/whoami"), http.calls());
    }

    @Test
    void onAPlaneWithoutControlUrlAControlMethodIsNeverSent() {
        Forgebench client = builder().baseUrl(PLANE).defaultHeader("Authorization", "Bearer proxy").build();
        ControlUrlRequiredException e = assertThrows(ControlUrlRequiredException.class,
                () -> client.environments().create("qa", null, null));
        assertTrue(e.getMessage().contains("controlUrl") && e.getMessage().contains("FORGEBENCH_CONTROL_URL"),
                e.getMessage());
        assertThrows(ControlUrlRequiredException.class, () -> client.agents().list());
        // One keyless check of the address, once per client; the calls themselves never left.
        assertEquals(List.of("GET plane.internal.test/health"), http.calls());
        assertFalse(http.requests.get(0).headers().firstValue("Authorization").isPresent());
    }

    @Test
    void theAsyncClientFailsTheSameWay() {
        try (AsyncForgebench client = builder().baseUrl(PLANE).buildAsync()) {
            CompletionException e = assertThrows(CompletionException.class, () -> client.workflows().list().join());
            assertInstanceOf(ControlUrlRequiredException.class, e.getCause());
        }
    }

    @Test
    void runsAndAgentTasksAreNotSentFromAPlane() {
        for (Forgebench client : List.of(builder().baseUrl(PLANE).controlUrl(CONTROL).build(),
                builder().baseUrl(PLANE).build())) {
            http.requests.clear();
            for (Runnable call : List.<Runnable>of(
                    () -> client.runs().create(Map.of("secret", 1)),
                    () -> client.agents().run("a1"),
                    // carries content: never to the control plane
                    () -> client.agents().run("a1", MessageRunParams.builder("a prompt").build()),
                    () -> client.agents().runStream("a1", MessageRunParams.builder("a prompt").build()),
                    () -> client.agents().call("billing", "hi"),
                    () -> client.agents().cancel("billing", "t1"),
                    () -> client.agents().nextTask(),
                    () -> client.agents().serve(task -> "ok", ServeOptions.builder().maxTasks(1).build()))) {
                FeatureNotOnDataPlaneException e = assertThrows(FeatureNotOnDataPlaneException.class, call::run);
                assertEquals("feature_not_on_data_plane", e.getCode());
                assertTrue(e.getMessage().contains("not available on your own deployment yet"), e.getMessage());
            }
            assertEquals(List.of("GET plane.internal.test/health"), http.calls());
        }
    }

    @Test
    void readingARunOrTaskGoesToTheControlPlaneWhichHoldsIt() {
        Forgebench both = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        both.runs().get("r1");
        both.agents().task("billing", "t1");
        assertEquals(List.of("GET control.test/v1/runs/r1", "GET control.test/v1/agents/billing/tasks/t1"),
                http.calls().stream().map(c -> c.split("\\?")[0]).collect(java.util.stream.Collectors.toList()));
        http.requests.clear();
        assertThrows(ControlUrlRequiredException.class, () -> builder().baseUrl(PLANE).build().runs().get("r1"));
        assertEquals(List.of("GET plane.internal.test/health"), http.calls());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "https://api.forgebench.ai/", "http://localhost:8000"})
    void anAddressThatCannotBeAPlaneCostsNoExtraRequest(String baseUrl) {
        Forgebench client = builder().baseUrl(baseUrl).build();
        client.environments().list();
        client.environments().list();
        assertEquals(2, http.requests.size());
        assertTrue(http.calls().stream().allMatch(c -> c.endsWith("/v1/environments")), http.calls().toString());
    }

    @Test
    void anotherHttpsAddressIsCheckedOnceOnlyBeforeAControlMethod() {
        Forgebench client = builder().baseUrl("https://self-hosted.test").build();
        ignoringTheStubReply(() -> client.chat().completions().create(chat()));
        client.environments().list();
        client.environments().list();
        assertEquals(List.of(
                "POST self-hosted.test/v1/chat/completions",
                "GET self-hosted.test/health",
                "GET self-hosted.test/v1/environments",
                "GET self-hosted.test/v1/environments"), http.calls());
    }

    @Test
    void anAddressThatCannotBeCheckedBehavesAsBeforeAndIsAskedAgain() {
        int[] attempt = {0};
        http.health = r -> {
            attempt[0]++;
            if (attempt[0] == 1) return null; // unreachable
            return attempt[0] == 2 ? new FakeHttpClient.Reply(503, "")
                    : new FakeHttpClient.Reply(200, "{\"own_data_plane\":true}");
        };
        Forgebench client = builder().baseUrl(PLANE).build();
        client.environments().list();
        client.environments().list();
        assertThrows(ControlUrlRequiredException.class, () -> client.environments().list());
    }

    @Test
    void theSameAddressTwiceIsNoPlane() {
        Forgebench client = builder().baseUrl(CONTROL).controlUrl(CONTROL + "/").build();
        ignoringTheStubReply(() -> client.runs().get("r1"));
        assertEquals(List.of("GET control.test/v1/runs/r1"), http.calls());
    }

    @Test
    void tracesGoToBaseUrl() {
        try (Forgebench client = builder(Map.of()).baseUrl(PLANE).controlUrl(CONTROL).build()) {
            client.tracing().startObservation(ObservationType.SPAN, "step").close();
            client.flush();
        }
        assertEquals(List.of("POST plane.internal.test/v1/observations/batch"), http.calls());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"detail\":{\"code\":\"workspace_on_data_plane\",\"data_plane_origin\":\"https://plane.internal.test\",\"message\":\"Use your plane.\"}}",
        "{\"error\":{\"code\":\"workspace_on_data_plane\",\"data_plane_origin\":\"https://plane.internal.test\",\"message\":\"Use your plane.\"}}",
        "{\"detail\":\"Use your plane.\",\"code\":\"workspace_on_data_plane\",\"data_plane_origin\":\"https://plane.internal.test\"}",
    })
    void aRefusalNamesThePlaneAndIsNotFollowed(String body) {
        http.reply = r -> new FakeHttpClient.Reply(403, body);
        Forgebench client = builder().baseUrl(CONTROL).maxRetries(2).build();
        WorkspaceOnDataPlaneException e = assertThrows(WorkspaceOnDataPlaneException.class,
                () -> client.chat().completions().create(chat()));
        assertInstanceOf(PermissionDeniedException.class, e);
        assertEquals(PLANE, e.getDataPlaneOrigin());
        assertEquals("Use your plane.", e.getDetail());
        assertThrows(WorkspaceOnDataPlaneException.class, () -> client.chat().completions().createStream(chat()));
        assertEquals(List.of("POST control.test/v1/chat/completions", "POST control.test/v1/chat/completions"),
                http.calls());
    }

    @Test
    void aRefusalWithoutAnAddress() {
        http.reply = r -> new FakeHttpClient.Reply(403,
                "{\"detail\":{\"code\":\"workspace_on_data_plane\",\"data_plane_origin\":null,\"message\":\"m\"}}");
        WorkspaceOnDataPlaneException e = assertThrows(WorkspaceOnDataPlaneException.class,
                () -> builder().build().chat().completions().create(chat()));
        assertNull(e.getDataPlaneOrigin());
    }

    // A control address without a base address would send model calls to the hosted default.

    private static final String HOSTED = "https://api.forgebench.ai";

    @Test
    void aControlUrlWithoutABaseUrlIsRefusedBeforeAnyRequest() {
        Map<String, String> none = Map.of("FORGEBENCH_TRACING_ENABLED", "false");
        for (Forgebench.Builder b : List.of(
                builder(none).controlUrl(CONTROL),
                builder(none).controlUrl(HOSTED),
                builder(Map.of("FORGEBENCH_CONTROL_URL", CONTROL)),
                builder(Map.of("FORGEBENCH_CONTROL_URL", "http://api.forgebench.ai")))) {
            for (Executable build : List.<Executable>of(b::build, b::buildAsync)) {
                BaseUrlRequiredException e = assertThrows(BaseUrlRequiredException.class, build);
                assertTrue(e.getMessage().contains("baseUrl (or FORGEBENCH_BASE_URL)"), e.getMessage());
            }
        }
        assertEquals(List.of(), http.calls());
    }

    @Test
    void theHostedControlUrlInTheEnvironmentStillWorksAndWarnsOnce() {
        List<String> warnings = new ArrayList<>();
        Logger logger = Logger.getLogger("forgebench");
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) {
                if (record.getMessage().contains("FORGEBENCH_BASE_URL")) warnings.add(record.getMessage());
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(handler);
        try {
            for (String env : List.of("https://API.forgebench.ai:443/", HOSTED)) {
                Forgebench client = builder(Map.of("FORGEBENCH_CONTROL_URL", env, "FORGEBENCH_TRACING_ENABLED",
                        "false")).build();
                ignoringTheStubReply(() -> client.chat().completions().create(chat()));
            }
        } finally {
            logger.removeHandler(handler);
        }
        assertEquals(List.of("POST api.forgebench.ai/v1/chat/completions",
                "POST api.forgebench.ai/v1/chat/completions"), http.calls());
        assertEquals(1, warnings.size(), warnings.toString());
    }
}

