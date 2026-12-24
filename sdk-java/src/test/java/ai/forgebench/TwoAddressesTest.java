package ai.forgebench;

import ai.forgebench.errors.ApiException;
import ai.forgebench.errors.BaseUrlRequiredException;
import ai.forgebench.errors.ConflictException;
import ai.forgebench.errors.ControlUrlRequiredException;
import ai.forgebench.errors.FeatureNotOnDataPlaneException;
import ai.forgebench.errors.NotFoundException;
import ai.forgebench.errors.PermissionDeniedException;
import ai.forgebench.errors.ServerException;
import ai.forgebench.errors.WorkspaceOnDataPlaneException;
import ai.forgebench.tracing.ObservationType;
import ai.forgebench.types.Task;
import ai.forgebench.types.TaskReply;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
        // A read asks the address first: a plane that lists the feature would be asked for the run or task itself.
        assertEquals(List.of("GET plane.internal.test/health", "GET control.test/v1/runs/r1",
                        "GET control.test/v1/agents/billing/tasks/t1"),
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

    // Agent tasks on a data plane (FB-2252): sent to a plane only when its /health lists agent_tasks.

    private static final String TASK = "{\"id\":\"t1\",\"context_id\":\"c1\",\"status\":{\"state\":\"working\"},"
            + "\"delivery\":\"pull\"}";
    private static final String COMPLETED = TASK.replace("working", "completed");

    private static final List<String> PLANE_TASK_CALLS = List.of(
            "GET plane.internal.test/health",
            "POST plane.internal.test/v1/agents/billing/tasks",
            "GET plane.internal.test/v1/agents/billing/tasks/t1",
            "POST plane.internal.test/v1/agents/billing/tasks/t1/cancel",
            "GET plane.internal.test/v1/agents/me/tasks/next",
            "POST plane.internal.test/v1/agents/me/tasks/t1/result");

    private static final List<String> HELD_READ = List.of(
            "GET plane.internal.test/health",
            "GET plane.internal.test/v1/agents/billing/tasks/t1",
            "GET control.test/v1/agents/billing/tasks/t1");

    private void health(String features) {
        http.health = r -> new FakeHttpClient.Reply(200,
                "{\"own_data_plane\":true" + (features == null ? "" : ",\"features\":" + features) + "}");
    }

    private void tasksPlane(FakeHttpClient.Reply reply) {
        health("[\"agent_tasks\"]");
        http.reply = r -> reply;
    }

    private static List<Runnable> taskCalls(Forgebench client) {
        return List.of(
                () -> client.agents().call("billing", "a prompt"),
                () -> client.agents().task("billing", "t1"),
                () -> client.agents().cancel("billing", "t1"),
                () -> client.agents().nextTask(),
                () -> client.agents().reply("t1", new TaskReply("completed", List.of(), null, null)));
    }

    private List<String> paths() {
        return http.calls().stream().map(c -> c.split("\\?")[0]).collect(java.util.stream.Collectors.toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void agentTasksGoToAPlaneThatListsThem(boolean withControlUrl) {
        tasksPlane(new FakeHttpClient.Reply(200, TASK));
        Forgebench.Builder builder = builder().baseUrl(PLANE);
        Forgebench client = (withControlUrl ? builder.controlUrl(CONTROL) : builder).build();
        taskCalls(client).forEach(Runnable::run);
        // One keyless question for the whole client, and nothing to the control plane.
        assertEquals(PLANE_TASK_CALLS, paths());
        assertFalse(http.requests.get(0).headers().firstValue("Authorization").isPresent());
    }

    @ParameterizedTest
    @ValueSource(strings = {"absent", "[]", "[\"agent_runs\"]", "\"agent_tasks\""})
    void aPlaneThatDoesNotListTasksIsSentNone(String features) {
        health(features.equals("absent") ? null : features);
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        for (Runnable call : List.<Runnable>of(
                () -> client.agents().call("billing", "a prompt"),
                () -> client.agents().cancel("billing", "t1"),
                () -> client.agents().nextTask(),
                () -> client.agents().reply("t1", new TaskReply("completed", List.of(), null, null)),
                () -> client.agents().serve(task -> "ok", ServeOptions.builder().maxTasks(1).build()))) {
            FeatureNotOnDataPlaneException e = assertThrows(FeatureNotOnDataPlaneException.class, call::run);
            assertTrue(e.getMessage().contains("turned on there first, and this app restarted"), e.getMessage());
        }
        assertEquals(List.of("GET plane.internal.test/health"), paths());
    }

    @Test
    void runsStayRefusedOnAPlaneThatListsTasks() {
        tasksPlane(new FakeHttpClient.Reply(200, TASK));
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        // A run made with runs().create can be turned on there; the one-answer run cannot.
        FeatureNotOnDataPlaneException run = assertThrows(FeatureNotOnDataPlaneException.class,
                () -> client.runs().create(Map.of("secret", 1)));
        assertTrue(run.getMessage().contains("turned on"), run.getMessage());
        FeatureNotOnDataPlaneException answer = assertThrows(FeatureNotOnDataPlaneException.class,
                () -> client.agents().run("a1", MessageRunParams.builder("a prompt").build()));
        assertFalse(answer.getMessage().contains("turned on"), answer.getMessage());
        assertEquals(List.of("GET plane.internal.test/health"), paths());
    }

    @Test
    void featuresOfAnAddressThatIsNoPlaneChangeNothing() {
        http.health = r -> new FakeHttpClient.Reply(200,
                "{\"own_data_plane\":false,\"features\":[\"agent_tasks\"]}");
        http.reply = r -> new FakeHttpClient.Reply(200, TASK);
        Forgebench client = builder().baseUrl("https://self-hosted.test").controlUrl(CONTROL).build();
        client.agents().call("billing", "hi");
        client.agents().task("billing", "t1");
        assertEquals(List.of(
                "GET self-hosted.test/health",
                "POST self-hosted.test/v1/agents/billing/tasks",
                "GET control.test/v1/agents/billing/tasks/t1"), paths());
    }

    @ParameterizedTest
    @CsvSource({"'',api.forgebench.ai", "http://localhost:8000,localhost"})
    void tasksWithoutAPlaneSendWhatTheySentBefore(String baseUrl, String host) {
        http.reply = r -> new FakeHttpClient.Reply(200, TASK);
        taskCalls(builder().baseUrl(baseUrl).build()).forEach(Runnable::run);
        assertEquals(PLANE_TASK_CALLS.stream().skip(1).map(c -> c.replace("plane.internal.test", host))
                .collect(java.util.stream.Collectors.toList()), paths());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "404|{\"detail\":\"task not found\"}",
        "403|{\"detail\":{\"code\":\"feature_not_on_data_plane\",\"message\":\"Not turned on.\"}}",
    })
    void aTaskThePlaneDoesNotHoldIsReadFromControl(int status, String body) {
        health("[\"agent_tasks\"]");
        http.reply = r -> r.uri().getHost().equals("plane.internal.test")
                ? new FakeHttpClient.Reply(status, body) : new FakeHttpClient.Reply(200, COMPLETED);
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        Task task = client.agents().task("billing", "t1", java.time.Duration.ofSeconds(5));
        assertEquals("completed", task.getState());
        assertEquals(HELD_READ, paths());
        assertEquals("wait=5", http.requests.get(2).uri().getQuery());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "401|{\"detail\":\"no\"}",
        "403|{\"detail\":{\"code\":\"not_permitted\",\"message\":\"no\"}}",
        "500|{\"detail\":\"no\"}",
    })
    void anotherRefusedTaskReadIsNotResentToControl(int status, String body) {
        tasksPlane(new FakeHttpClient.Reply(status, body));
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        ApiException e = assertThrows(ApiException.class, () -> client.agents().task("billing", "t1"));
        assertEquals(status, e.getStatusCode());
        assertEquals(HELD_READ.subList(0, 2), paths());
    }

    @Test
    void aMissingTaskWithoutControlUrlIsNotFound() {
        tasksPlane(new FakeHttpClient.Reply(404, "{\"detail\":\"task not found\"}"));
        Forgebench client = builder().baseUrl(PLANE).build();
        assertThrows(NotFoundException.class, () -> client.agents().task("billing", "t1"));
        assertEquals(HELD_READ.subList(0, 2), paths());
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 404})
    void aRefusedNewTaskOrCancelIsNeverResentToControl(int status) {
        tasksPlane(new FakeHttpClient.Reply(status,
                "{\"detail\":{\"code\":\"feature_not_on_data_plane\",\"message\":\"Not turned on.\"}}"));
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        assertThrows(ApiException.class, () -> client.agents().call("billing", "a prompt"));
        assertThrows(ApiException.class, () -> client.agents().cancel("billing", "t1"));
        assertEquals(List.of(PLANE_TASK_CALLS.get(0), PLANE_TASK_CALLS.get(1), PLANE_TASK_CALLS.get(3)), paths());
    }

    @ParameterizedTest
    @CsvSource({
        "403,agent_tasks_stopped,ai.forgebench.errors.PermissionDeniedException",
        "503,agent_tasks_recovering,ai.forgebench.errors.ServerException",
        "409,agent_task_storage_full,ai.forgebench.errors.ConflictException",
        "409,push_delivery_not_on_data_plane,ai.forgebench.errors.ConflictException",
    })
    void aPlaneRefusalOfANewTaskReachesTheCallerAndIsSentOnce(int status, String code,
                                                              Class<? extends ApiException> type) {
        tasksPlane(new FakeHttpClient.Reply(status,
                "{\"detail\":{\"code\":\"" + code + "\",\"message\":\"no\"}}"));
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).maxRetries(2).build();
        ApiException e = assertThrows(type, () -> client.agents().call("billing", "hi"));
        assertEquals(code, e.getCode());
        assertEquals(PLANE_TASK_CALLS.subList(0, 2), paths());
    }

    @Test
    void aWorkerStopsOnARefusedClaim() {
        tasksPlane(new FakeHttpClient.Reply(403,
                "{\"detail\":{\"code\":\"feature_not_on_data_plane\",\"message\":\"Not turned on.\"}}"));
        Forgebench client = builder().baseUrl(PLANE).maxRetries(2).build();
        PermissionDeniedException e = assertThrows(PermissionDeniedException.class,
                () -> client.agents().serve(task -> "ok", ServeOptions.builder().maxTasks(3).build()));
        assertEquals("feature_not_on_data_plane", e.getCode());
        assertEquals(List.of("GET plane.internal.test/health", "GET plane.internal.test/v1/agents/me/tasks/next"),
                paths());
    }

    @Test
    void aFailedCheckSendsTasksToBaseUrlOncePerCallAndAsksAgain() {
        int[] asked = {0};
        http.health = r -> new FakeHttpClient.Reply(++asked[0] < 3 ? 503 : 200,
                "{\"own_data_plane\":true,\"features\":[\"agent_tasks\"]}");
        http.reply = r -> new FakeHttpClient.Reply(200, TASK);
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        client.agents().call("billing", "hi");
        client.agents().task("billing", "t1");
        client.agents().task("billing", "t1");
        assertEquals(List.of(
                "GET plane.internal.test/health",
                "POST plane.internal.test/v1/agents/billing/tasks",
                "GET plane.internal.test/health",
                "GET plane.internal.test/v1/agents/billing/tasks/t1",
                "GET plane.internal.test/health",
                "GET plane.internal.test/v1/agents/billing/tasks/t1"), paths());
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 503})
    void whileTheCheckFailsATaskThePlaneHoldsIsReadThereOnly(int status) {
        http.health = r -> new FakeHttpClient.Reply(status, "");
        http.reply = r -> r.uri().getHost().equals("control.test")
                ? new FakeHttpClient.Reply(404, "{\"detail\":\"task not found\"}")
                : new FakeHttpClient.Reply(200, TASK);
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        assertEquals("t1", client.agents().task("billing", "t1").getId());
        assertEquals(HELD_READ.subList(0, 2), paths());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "404|{\"detail\":\"task not found\"}",
        "403|{\"detail\":{\"code\":\"feature_not_on_data_plane\",\"message\":\"Not turned on.\"}}",
    })
    void whileTheCheckFailsATaskThePlaneDoesNotHoldIsReadFromControl(int status, String body) {
        http.health = r -> new FakeHttpClient.Reply(503, "");
        http.reply = r -> r.uri().getHost().equals("plane.internal.test")
                ? new FakeHttpClient.Reply(status, body) : new FakeHttpClient.Reply(200, COMPLETED);
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        assertEquals("completed", client.agents().task("billing", "t1").getState());
        assertEquals(HELD_READ, paths());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "404|{\"detail\":\"task not found\"}|task not found",
        "403|{\"detail\":{\"code\":\"feature_not_on_data_plane\",\"message\":\"Not turned on.\"}}|Not turned on.",
    })
    void thePlaneAnswersWhenTheControlPlaneHasNoCopy(int status, String body, String words) {
        // 0: the control plane cannot be reached.
        for (int control : new int[] {0, 401, 404, 500}) {
            tasksPlane(new FakeHttpClient.Reply(status, body));
            http.reply = r -> {
                if (r.uri().getHost().equals("plane.internal.test")) return new FakeHttpClient.Reply(status, body);
                return control == 0 ? null : new FakeHttpClient.Reply(control, "{\"detail\":\"control's words\"}");
            };
            http.requests.clear();
            Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
            ApiException e = assertThrows(ApiException.class, () -> client.agents().task("billing", "t1"));
            assertEquals(status, e.getStatusCode());
            assertEquals(words, e.getDetail());
            assertEquals(HELD_READ, paths());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTaskReadSentToControlIsNotSentTwice(boolean plane) {
        http.health = r -> new FakeHttpClient.Reply(200, "{\"own_data_plane\":" + plane + "}");
        http.reply = r -> new FakeHttpClient.Reply(404, "{\"detail\":\"task not found\"}");
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        assertThrows(NotFoundException.class, () -> client.agents().task("billing", "t1"));
        assertEquals(List.of(HELD_READ.get(0), HELD_READ.get(2)), paths());
    }

    // The first check fails, so the read goes to baseUrl; a second call's check succeeds before the answer is in.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCheckThatAnswersWhileAReadIsOutDoesNotLoseTheTask(boolean plane) {
        int[] asked = {0};
        http.health = r -> new FakeHttpClient.Reply(++asked[0] == 1 ? 503 : 200,
                "{\"own_data_plane\":" + plane + "}");
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        http.reply = r -> {
            if (r.uri().getHost().equals("control.test")) return new FakeHttpClient.Reply(200, TASK);
            client.agents().task("billing", "t2");
            return new FakeHttpClient.Reply(403,
                    "{\"detail\":{\"code\":\"feature_not_on_data_plane\",\"message\":\"Not turned on.\"}}");
        };
        assertEquals("t1", client.agents().task("billing", "t1").getId());
        assertEquals(List.of(HELD_READ.get(0), HELD_READ.get(1), HELD_READ.get(0),
                "GET control.test/v1/agents/billing/tasks/t2", HELD_READ.get(2)), paths());
    }

    // Agent runs on a data plane (FB-2267): sent to a plane only when its /health lists `agent_runs`.

    private static final String RUN = "{\"id\":\"r1\",\"status\":\"succeeded\",\"model\":\"m\"}";

    private static final List<String> PLANE_RUN_CALLS = List.of(
            "GET plane.internal.test/health",
            "POST plane.internal.test/v1/runs",
            "GET plane.internal.test/v1/runs/r1",
            "GET plane.internal.test/v1/runs/r1",
            "POST plane.internal.test/v1/runs");

    private static final List<String> HELD_RUN_READ = List.of(
            "GET plane.internal.test/health",
            "GET plane.internal.test/v1/runs/r1",
            "GET control.test/v1/runs/r1");

    private void runsPlane(FakeHttpClient.Reply reply) {
        health("[\"agent_runs\"]");
        http.reply = r -> reply;
    }

    private static List<Runnable> runCalls(Forgebench client) {
        return List.of(
                () -> client.runs().create(Map.of("secret", 1)),
                () -> client.runs().get("r1"),
                () -> client.runs().waitFor("r1"),
                () -> client.agents().run("a1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void agentRunsGoToAPlaneThatListsThem(boolean withControlUrl) {
        runsPlane(new FakeHttpClient.Reply(200, RUN));
        Forgebench.Builder builder = builder().baseUrl(PLANE);
        Forgebench client = (withControlUrl ? builder.controlUrl(CONTROL) : builder).build();
        runCalls(client).forEach(Runnable::run);
        // One keyless question for the whole client, and no run to the control plane.
        assertEquals(PLANE_RUN_CALLS, paths());
        assertFalse(http.requests.get(0).headers().firstValue("Authorization").isPresent());
    }

    @Test
    void agentRunsGoToAPlaneThatListsThemAsync() {
        runsPlane(new FakeHttpClient.Reply(200, RUN));
        try (AsyncForgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).buildAsync()) {
            client.runs().create(Map.of("secret", 1)).join();
            client.runs().get("r1").join();
        }
        assertEquals(PLANE_RUN_CALLS.subList(0, 3), paths());
    }

    @Test
    void aPinnedRunAndAOneAnswerRunStayRefusedOnAPlaneThatListsRuns() {
        runsPlane(new FakeHttpClient.Reply(200, RUN));
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        for (Runnable call : List.<Runnable>of(
                () -> client.runs().createPinned("d1", "v1", Map.of("secret", 1)),
                () -> client.agents().run("a1", MessageRunParams.builder("a prompt").build()),
                () -> client.agents().runStream("a1", MessageRunParams.builder("a prompt").build()),
                () -> client.agents().call("billing", "a prompt"))) {
            assertThrows(FeatureNotOnDataPlaneException.class, call::run);
        }
        assertEquals(List.of("GET plane.internal.test/health"), paths());
    }

    @ParameterizedTest
    @ValueSource(strings = {"absent", "[]", "[\"agent_tasks\"]", "\"agent_runs\""})
    void aPlaneThatDoesNotListRunsIsSentNone(String features) {
        health(features.equals("absent") ? null : features);
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        for (Runnable call : List.<Runnable>of(
                () -> client.runs().create(Map.of("secret", 1)),
                () -> client.agents().run("a1"))) {
            FeatureNotOnDataPlaneException e = assertThrows(FeatureNotOnDataPlaneException.class, call::run);
            assertTrue(e.getMessage().contains("turned on there first, and this app restarted"), e.getMessage());
        }
        assertEquals(List.of("GET plane.internal.test/health"), paths());
    }

    // What a run may already have done when the answer is lost or bad: none of these sends it again.
    @ParameterizedTest
    @ValueSource(strings = {"timeout", "reset", "408", "425", "500", "502", "503", "504"})
    void aRunIsNeverResent(String failure) {
        runsPlane(failure.equals("timeout")
                ? FakeHttpClient.Reply.lost(new java.net.http.HttpTimeoutException("request timed out"))
                : failure.equals("reset") ? FakeHttpClient.Reply.lost(new IOException("connection reset"))
                : new FakeHttpClient.Reply(Integer.parseInt(failure), "{\"detail\":\"no\"}"));
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).maxRetries(2).build();
        assertThrows(ai.forgebench.errors.ForgebenchException.class, () -> client.runs().create(Map.of("q", 1)));
        assertEquals(PLANE_RUN_CALLS.subList(0, 2), paths());
        http.requests.clear();
        try (AsyncForgebench async = builder().baseUrl(PLANE).controlUrl(CONTROL).maxRetries(2).buildAsync()) {
            assertThrows(CompletionException.class, () -> async.agents().run("a1").join());
        }
        assertEquals(PLANE_RUN_CALLS.subList(0, 2), paths());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "404|{\"detail\":\"run not found\"}",
        "403|{\"detail\":{\"code\":\"feature_not_on_data_plane\",\"message\":\"Not turned on.\"}}",
    })
    void aRunThePlaneDoesNotHoldIsReadFromControl(int status, String body) {
        health("[\"agent_runs\"]");
        http.reply = r -> r.uri().getHost().equals("plane.internal.test")
                ? new FakeHttpClient.Reply(status, body) : new FakeHttpClient.Reply(200, RUN);
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        assertEquals("succeeded", client.runs().get("r1").getStatus());
        assertEquals(HELD_RUN_READ, paths());
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 500})
    void anotherRefusedRunReadIsNotResentToControl(int status) {
        runsPlane(new FakeHttpClient.Reply(status, "{\"detail\":\"not permitted to read this run\"}"));
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        ApiException e = assertThrows(ApiException.class, () -> client.runs().get("r1"));
        assertEquals(status, e.getStatusCode());
        assertEquals(HELD_RUN_READ.subList(0, 2), paths());
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 503})
    void whileTheCheckFailsARunIsReadFromTheAddressItWasSentTo(int status) {
        http.health = r -> new FakeHttpClient.Reply(status, "");
        http.reply = r -> new FakeHttpClient.Reply(200, RUN);
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        client.runs().create(Map.of("secret", 1));
        client.runs().get("r1");
        assertEquals(List.of(
                "GET plane.internal.test/health",
                "POST plane.internal.test/v1/runs",
                "GET plane.internal.test/health",
                "GET plane.internal.test/v1/runs/r1"), paths());
    }

    @Test
    void featuresOfAnAddressThatIsNoPlaneChangeNothingForRuns() {
        http.health = r -> new FakeHttpClient.Reply(200,
                "{\"own_data_plane\":false,\"features\":[\"agent_runs\"]}");
        http.reply = r -> new FakeHttpClient.Reply(200, RUN);
        Forgebench client = builder().baseUrl("https://self-hosted.test").controlUrl(CONTROL).build();
        client.runs().create(Map.of("q", 1));
        client.runs().get("r1");
        assertEquals(List.of(
                "GET self-hosted.test/health",
                "POST self-hosted.test/v1/runs",
                "GET control.test/v1/runs/r1"), paths());
    }

    @ParameterizedTest
    @CsvSource({"'',api.forgebench.ai", "http://localhost:8000,localhost"})
    void runsWithoutAPlaneSendWhatTheySentBefore(String baseUrl, String host) {
        http.reply = r -> new FakeHttpClient.Reply(200, RUN);
        runCalls(builder().baseUrl(baseUrl).build()).forEach(Runnable::run);
        assertEquals(PLANE_RUN_CALLS.stream().skip(1).map(c -> c.replace("plane.internal.test", host))
                .collect(java.util.stream.Collectors.toList()), paths());
    }

    // The first check fails, so the read goes to baseUrl; a second call's check succeeds before the answer is in.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "true|404|{\"detail\":\"run not found\"}",
        "false|404|{\"detail\":\"run not found\"}",
        "true|403|{\"detail\":{\"code\":\"feature_not_on_data_plane\",\"message\":\"Not turned on.\"}}",
        "false|403|{\"detail\":{\"code\":\"feature_not_on_data_plane\",\"message\":\"Not turned on.\"}}",
    })
    void aCheckThatAnswersWhileARunReadIsOutDoesNotLoseTheRun(boolean plane, int status, String body) {
        int[] asked = {0};
        http.health = r -> new FakeHttpClient.Reply(++asked[0] == 1 ? 503 : 200,
                "{\"own_data_plane\":" + plane + "}");
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        http.reply = r -> {
            if (r.uri().getHost().equals("control.test")) return new FakeHttpClient.Reply(200, RUN);
            client.runs().get("r2");
            return new FakeHttpClient.Reply(status, body);
        };
        assertEquals("r1", client.runs().get("r1").getId());
        assertEquals(List.of(HELD_RUN_READ.get(0), HELD_RUN_READ.get(1), HELD_RUN_READ.get(0),
                "GET control.test/v1/runs/r2", HELD_RUN_READ.get(2)), paths());
    }

    // A /health that is not answered with 200 and a JSON object says nothing about the address.

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "204|''", "301|''", "401|''", "403|''", "404|''", "200|<html>Sign in</html>", "200|[]",
    })
    void aPlaneWhoseHealthIsRefusedIsStillSentItsRunsAndTasks(int status, String text) {
        http.health = r -> new FakeHttpClient.Reply(status, text);
        http.reply = r -> new FakeHttpClient.Reply(200, r.uri().getPath().contains("/tasks/") ? TASK : RUN);
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        client.runs().create(Map.of("secret", 1));
        client.runs().get("r1");
        client.runs().get("r1");
        client.agents().task("billing", "t1");
        // Asked once: not again until the wait is over.
        assertEquals(List.of(
                "GET plane.internal.test/health",
                "POST plane.internal.test/v1/runs",
                "GET plane.internal.test/v1/runs/r1",
                "GET plane.internal.test/v1/runs/r1",
                "GET plane.internal.test/v1/agents/billing/tasks/t1"), paths());
    }

    @Test
    void anAddressWhoseHealthIsNeverFoundKeepsWorking() {
        http.health = r -> new FakeHttpClient.Reply(404, "");
        http.reply = r -> r.uri().getHost().equals("self-hosted.test") && r.uri().getPath().equals("/v1/runs/r1")
                ? new FakeHttpClient.Reply(404, "{\"detail\":\"Not Found\"}") : new FakeHttpClient.Reply(200, RUN);
        Forgebench client = builder().baseUrl("https://self-hosted.test").controlUrl(CONTROL).build();
        assertEquals("r1", client.runs().get("r1").getId());
        ignoringTheStubReply(() -> client.environments().list());
        assertEquals(List.of(
                "GET self-hosted.test/health",
                "GET self-hosted.test/v1/runs/r1",
                "GET control.test/v1/runs/r1",
                "GET control.test/v1/environments"), paths());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"404|''", "200|<html>Sign in</html>"})
    void aRefusedHealthIsAskedAgainAfterTheWait(int status, String text) {
        http.health = r -> new FakeHttpClient.Reply(status, text);
        Addresses addresses = new Addresses(PLANE, CONTROL, http, Map.of());
        addresses.resolve("/v1/runs/r1");
        addresses.resolve("/v1/runs/r1");
        assertEquals(List.of("GET plane.internal.test/health"), paths());
        addresses.askAfter = System.nanoTime();
        addresses.resolve("/v1/runs/r1");
        assertEquals(List.of("GET plane.internal.test/health", "GET plane.internal.test/health"), paths());
    }

    // Ids and agent names are one path segment each, encoded as the Python and TypeScript SDKs encode them.

    private List<String> rawPaths() {
        return http.requests.stream().map(r -> r.method() + " " + r.uri().getRawPath())
                .collect(java.util.stream.Collectors.toList());
    }

    @Test
    void idsAndAgentNamesAreEncodedInEveryPath() {
        String claimed = TASK.replace("\"t1\"", "\"t 1\"");
        http.reply = r -> new FakeHttpClient.Reply(200, r.uri().getPath().startsWith("/v1/runs") ? RUN : claimed);
        Forgebench client = builder().baseUrl("http://localhost:8000").build();
        client.runs().get("a b/c?d");
        client.runs().waitFor("a b");
        client.agents().call("bill ing/eu", "hi");
        client.agents().task("bill ing/eu", "t 1");
        client.agents().cancel("bill ing/eu", "t 1");
        client.agents().reply("t 1", new TaskReply("completed", List.of(), null, null));
        // Claim, the heartbeat at claim, the reply.
        client.agents().serve(task -> "ok", ServeOptions.builder().maxTasks(1).build());
        assertEquals(List.of(
                "GET /v1/runs/a%20b%2Fc%3Fd",
                "GET /v1/runs/a%20b",
                "POST /v1/agents/bill%20ing%2Feu/tasks",
                "GET /v1/agents/bill%20ing%2Feu/tasks/t%201",
                "POST /v1/agents/bill%20ing%2Feu/tasks/t%201/cancel",
                "POST /v1/agents/me/tasks/t%201/result",
                "GET /v1/agents/me/tasks/next",
                "POST /v1/agents/me/tasks/t%201/result",
                "POST /v1/agents/me/tasks/t%201/result"), rawPaths());
    }

    @Test
    void anEncodedRunThePlaneDoesNotHoldIsReadFromControl() {
        health("[\"agent_runs\"]");
        http.reply = r -> r.uri().getHost().equals("plane.internal.test")
                ? new FakeHttpClient.Reply(404, "{\"detail\":\"run not found\"}") : new FakeHttpClient.Reply(200, RUN);
        Forgebench client = builder().baseUrl(PLANE).controlUrl(CONTROL).build();
        client.runs().get("r 1");
        assertEquals(List.of("GET /health", "GET /v1/runs/r%201", "GET /v1/runs/r%201"), rawPaths());
        assertEquals("control.test", http.requests.get(2).uri().getHost());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ".", ".."})
    void anIdThatWouldChangeTheRouteIsNotSent(String id) {
        Forgebench client = builder().baseUrl("http://localhost:8000").build();
        for (Executable call : List.<Executable>of(
                () -> client.runs().get(id),
                () -> client.agents().call(id, "hi"),
                () -> client.agents().task("billing", id),
                () -> client.agents().cancel(id, "t1"),
                () -> client.agents().reply(id, new TaskReply("completed", List.of(), null, null)))) {
            assertThrows(IllegalArgumentException.class, call);
        }
        assertEquals(List.of(), rawPaths());
    }
}
