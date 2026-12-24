package ai.forgebench;

import ai.forgebench.errors.ControlUrlRequiredException;
import ai.forgebench.errors.FeatureNotOnDataPlaneException;
import ai.forgebench.types.TaskReply;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.http.HttpRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Every SDK method, checked against the server's route list (packages/route-contract/routes.json). The list is
 * not copied to the public SDK repository, so the route test skips there.
 */
class RouteContractTest {
    private static final Path CONTRACT = Path.of("../route-contract/routes.json");
    private static final ChatCompletionRequest CHAT =
            ChatCompletionRequest.builder().model("m").addMessage(ChatMessage.user("hi")).build();
    // Enough of a reply that a method with two requests reaches the second.
    private static final String REPLY =
            "{\"id\":\"x1\",\"name\":\"n\",\"state\":\"completed\",\"status\":\"succeeded\"}";

    private interface Call {
        void on(Forgebench client);
    }

    // One entry per public method; a method missing here fails everyMethodIsListed.
    private static final Map<String, List<Call>> CALLS = new LinkedHashMap<>();

    private static void calls(String name, Call... each) {
        CALLS.put(name, List.of(each));
    }

    @BeforeAll
    static void table() {
        CALLS.clear();
        calls("Completions.create",
                c -> c.chat().completions().create(CHAT));
        calls("Completions.createStream",
                c -> c.chat().completions().createStream(CHAT).iterator().hasNext());
        calls("Transcriptions.create",
                c -> c.audio().transcriptions().create(TranscriptionParams.builder().file(new byte[] {1}, "a.wav", "audio/wav").model("m").build()));
        calls("Speech.create",
                c -> c.audio().speech().create(SpeechParams.builder().model("m").input("hi").voice("v").build()));
        calls("Policy.get",
                c -> c.voice().policy().get());
        calls("Policy.update",
                c -> c.voice().policy().update(Map.of()));
        calls("Assets.list",
                c -> c.voice().assets().list());
        calls("Assets.create",
                c -> c.voice().assets().create(Map.of()));
        calls("Assets.update",
                c -> c.voice().assets().update("x1", VoiceAssetUpdate.builder().displayName("d")));
        calls("Assets.revoke",
                c -> c.voice().assets().revoke("x1"));
        calls("Consents.list",
                c -> c.voice().consents().list());
        calls("Consents.create",
                c -> c.voice().consents().create(Map.of()));
        calls("Consents.revoke",
                c -> c.voice().consents().revoke("x1"));
        calls("Agents.list",
                c -> c.agents().list(),
                c -> c.agents().list("qa"));
        calls("Agents.environments",
                c -> c.agents().environments("x1"));
        calls("Agents.addToEnvironment",
                c -> c.agents().addToEnvironment("x1", "qa", Map.of()));
        calls("Agents.promote",
                c -> c.agents().promote("x1", "prod", false));
        calls("Agents.create",
                c -> c.agents().create(AgentCreateParams.builder().name("n").ownerIdentityId("o").build()));
        calls("Agents.register",
                c -> c.agents().register(Map.of("name", "n")));
        calls("Agents.run",
                c -> c.agents().run("x1"),
                c -> c.agents().run("x1", MessageRunParams.builder("hi").build()));
        calls("Agents.runStream",
                c -> c.agents().runStream("x1", MessageRunParams.builder("hi").build()).iterator().hasNext());
        calls("Agents.call",
                c -> c.agents().call("x1", "hi"));
        calls("Agents.task",
                c -> c.agents().task("x1", "t1"));
        calls("Agents.cancel",
                c -> c.agents().cancel("x1", "t1"));
        calls("Agents.nextTask",
                c -> c.agents().nextTask());
        calls("Agents.reply",
                c -> c.agents().reply("t1", new TaskReply("completed", List.of(), null, null)));
        calls("Agents.serve",
                c -> c.agents().serve(task -> "ok", ServeOptions.builder().maxTasks(1).build()));
        calls("Runs.create",
                c -> c.runs().create(Map.of()),
                c -> c.runs().create("x1", Map.of(), "m"));
        calls("Runs.createPinned",
                c -> c.runs().createPinned("d1", "v1", Map.of()));
        calls("Runs.get",
                c -> c.runs().get("x1"));
        calls("Runs.waitFor",
                c -> c.runs().waitFor("x1", Duration.ofMillis(1), Duration.ofMillis(1)));
        calls("Workflows.list",
                c -> c.workflows().list());
        calls("Workflows.get",
                c -> c.workflows().get("w"));
        calls("Workflows.checks",
                c -> c.workflows().checks("w"),
                c -> c.workflows().checks("w", "qa"));
        calls("Workflows.placeEnvironment",
                c -> c.workflows().placeEnvironment("w", "qa"));
        calls("Workflows.promote",
                c -> c.workflows().promote("w", "qa", "prod", false, false));
        calls("Workflows.register",
                c -> c.workflows().register(Map.of()));
        calls("Workflows.suggestions",
                c -> c.workflows().suggestions());
        calls("Workflows.acceptSuggestion",
                c -> c.workflows().acceptSuggestion("f", Map.of()));
        calls("Workflows.dismissSuggestion",
                c -> c.workflows().dismissSuggestion("f"));
        calls("Environments.list",
                c -> c.environments().list());
        calls("Environments.create",
                c -> c.environments().create("n", null, null));
        calls("Environments.update",
                c -> c.environments().update("qa", "n", null));
        calls("Environments.reorder",
                c -> c.environments().reorder(List.of("qa")));
        calls("Environments.delete",
                c -> c.environments().delete("qa"));
        calls("AgentTools.list",
                c -> c.agentTools().list());
        calls("AgentTools.openaiSchema",
                c -> c.agentTools().openaiSchema());
        calls("AgentTools.report",
                c -> c.agentTools().report("c", "t", null, null, null));
        calls("AgentTools.dispatch",
                c -> c.agentTools().dispatch(List.of(Map.of("id", "1", "function", Map.of("name", "t", "arguments", "{}"))), (n, a) -> "ok", "c"));
        calls("Account.whoami",
                c -> c.account().whoami());
        calls("Account.meteringSummary",
                c -> c.account().meteringSummary());
        calls("Step.chat",
                c -> c.workflow("w", Map.of("s", "sk_s")).run().step("s").chat(CHAT));
    }

    private static final class Route {
        final String method;
        final String template;
        final Pattern path;
        final String side;

        Route(String key, String side) {
            String[] parts = key.split(" ", 2);
            this.method = parts[0];
            this.template = parts[1];
            this.path = Pattern.compile(template.replace(".", "\\.")
                    .replaceAll("\\{[^}]*:path\\}", ".+").replaceAll("\\{[^}]*\\}", "[^/]+"));
            this.side = side;
        }

        long parameters() {
            return template.chars().filter(ch -> ch == '{').count();
        }
    }

    private static List<Route> routes() throws IOException {
        JsonNode node = new ObjectMapper().readTree(Files.readString(CONTRACT)).get("routes");
        List<Route> out = new ArrayList<>();
        node.fields().forEachRemaining(e ->
                out.add(new Route(e.getKey(), e.getValue().asText())));
        // A literal segment beats a parameter: /v1/agents/me/... before /v1/agents/{id}.
        out.sort(Comparator.comparingLong(Route::parameters));
        return out;
    }

    private static final Set<String> FEATURE_SIDES = Set.of("agent_tasks", "agent_runs");

    private static String sideOf(List<Route> routes, HttpRequest r, boolean listed) {
        return routes.stream()
                .filter(route -> route.method.equals(r.method()) && route.path.matcher(r.uri().getPath()).matches())
                // The stub plane lists no features, so tasks and runs are not there; one already held is read from control.
                .map(route -> !FEATURE_SIDES.contains(route.side) ? route.side
                        : listed ? "data"
                        : r.method().equals("GET") && !r.uri().getPath().endsWith("/next") ? "control" : "not_on_plane")
                .findFirst()
                .orElseThrow(() -> new AssertionError(r.method() + " " + r.uri().getPath()
                        + " is not a route the server has"));
    }

    private static final class Sent {
        final List<HttpRequest> requests = new ArrayList<>();
        RuntimeException refused;
    }

    private static Sent send(Call call, boolean plane, boolean listed) {
        FakeHttpClient http = new FakeHttpClient();
        http.reply = r -> new FakeHttpClient.Reply(200, REPLY);
        String features = listed ? "[\"agent_tasks\",\"agent_runs\"]" : "[]";
        http.health = r -> new FakeHttpClient.Reply(200,
                "{\"own_data_plane\":" + plane + ",\"features\":" + features + "}");
        Forgebench.Builder builder = Forgebench.builder()
                .env(Map.of("FORGEBENCH_TRACING_ENABLED", "false")::get)
                .apiKey("sk").httpClient(http).maxRetries(0);
        Forgebench client = plane
                ? builder.baseUrl("https://plane.internal.test").controlUrl("https://control.test").build()
                : builder.baseUrl("https://control.test").build();
        Sent sent = new Sent();
        try {
            call.on(client);
        } catch (ControlUrlRequiredException | FeatureNotOnDataPlaneException e) {
            sent.refused = e;
        } catch (RuntimeException e) {
            // the stub reply need not parse; the requests are what is checked
        }
        sent.requests.addAll(http.requests);
        sent.requests.removeIf(r -> r.uri().getPath().equals("/health"));
        return sent;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void everyMethodGoesToTheSideTheRouteListSays(boolean listed) throws IOException {
        assumeTrue(Files.exists(CONTRACT), "the route list is not shipped with the public SDKs");
        List<Route> routes = routes();
        for (Map.Entry<String, List<Call>> entry : CALLS.entrySet()) {
            for (Call call : entry.getValue()) {
                String name = entry.getKey();
                // Without a plane: record which routes the method uses, all of them on the one address.
                Sent without = send(call, false, listed);
                assertFalse(without.requests.isEmpty(), name);
                assertTrue(without.requests.stream().allMatch(r -> r.uri().getHost().equals("control.test")), name);
                List<String> sides = without.requests.stream().map(r -> sideOf(routes, r, listed))
                        .collect(Collectors.toList());

                Sent onPlane = send(call, true, listed);
                if (sides.contains("not_on_plane")) {
                    assertTrue(onPlane.refused instanceof FeatureNotOnDataPlaneException, name);
                    assertTrue(onPlane.requests.isEmpty(), name);
                    continue;
                }
                assertEquals(null, onPlane.refused, name);
                List<String> expected = new ArrayList<>();
                for (int i = 0; i < sides.size(); i++) {
                    String host = sides.get(i).equals("control") ? "control.test" : "plane.internal.test";
                    expected.add(host + without.requests.get(i).uri().getPath());
                }
                assertEquals(expected, onPlane.requests.stream()
                        .map(r -> r.uri().getHost() + r.uri().getPath()).collect(Collectors.toList()), name);
            }
        }
    }

    @Test
    void everyMethodIsListed() {
        List<Class<?>> resources = List.of(Completions.class, Audio.Transcriptions.class, Audio.Speech.class,
                Voice.Policy.class, Voice.Assets.class, Voice.Consents.class, Agents.class, Runs.class,
                Workflows.class, Environments.class, AgentTools.class, Account.class, Workflow.Run.Step.class);
        TreeSet<String> found = new TreeSet<>();
        for (Class<?> resource : resources) {
            for (Method m : resource.getDeclaredMethods()) {
                if (Modifier.isPublic(m.getModifiers()) && !Modifier.isStatic(m.getModifiers()) && !m.isSynthetic()) {
                    found.add(resource.getSimpleName() + "." + m.getName());
                }
            }
        }
        found.remove("Step.name");
        assertEquals(new TreeSet<>(CALLS.keySet()), found);

        // A new resource group on the client must be added above too.
        TreeSet<String> groups = new TreeSet<>();
        for (Method m : Forgebench.class.getDeclaredMethods()) {
            if (Modifier.isPublic(m.getModifiers()) && !Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 0 && m.getReturnType().getPackageName().equals("ai.forgebench")) {
                groups.add(m.getName());
            }
        }
        assertEquals(new TreeSet<>(List.of("account", "agentTools", "agents", "audio", "chat", "environments",
                "runs", "voice", "workflows")), groups);
    }
}
