package ai.forgebench;

import ai.forgebench.errors.ConflictException;
import ai.forgebench.errors.NotFoundException;
import ai.forgebench.errors.ValidationException;
import ai.forgebench.types.Agent;
import ai.forgebench.types.Run;
import ai.forgebench.types.Task;
import ai.forgebench.types.TaskReply;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Agents: registry ({@code /v1/agents}), runs through the runs subsystem, and
 * agent-to-agent tasks through the door (A2A).
 */
public final class Agents {
    private final Transport t;
    private final Runs runs;

    Agents(Transport transport, Runs runs) {
        this.t = transport;
        this.runs = runs;
    }

    public List<Agent> list() {
        JsonNode data = t.request("GET", "/v1/agents", null, null, null);
        JsonNode items = data == null ? null : data.isArray() ? data : data.get("data");
        List<Agent> out = new ArrayList<>();
        if (items != null) for (JsonNode a : items) out.add(t.convert(a, Agent.class));
        return out;
    }

    /** Agents, only the instances in the environment with this slug. */
    public List<Agent> list(String environment) {
        JsonNode data = t.request("GET", "/v1/agents", null, Map.of("environment", environment), null);
        JsonNode items = data == null ? null : data.isArray() ? data : data.get("data");
        List<Agent> out = new ArrayList<>();
        if (items != null) for (JsonNode a : items) out.add(t.convert(a, Agent.class));
        return out;
    }

    /** One agent in every environment: its instance in each (or null) and the settings that differ from the previous stage. */
    public Map<String, Object> environments(String agentId) {
        return Transport.toMap(t.request("GET", "/v1/agents/" + Transport.seg(agentId) + "/environments", null, null, null));
    }

    /**
     * Place an environment-less agent in {@code environment} (same agent, same key; {@code mode: "placed"}), or add an
     * instance of it to another (new agent and key, own budget; {@code mode: "added"}, raw key in {@code credential}
     * once). {@code opts} may hold {@code monthly_budget_usd}, {@code monthly_token_limit}, {@code issue_credential}
     * ({@code false} = sealed); may be null. Needs a Team or Enterprise plan.
     */
    public Map<String, Object> addToEnvironment(String agentId, String environment, Map<String, ?> opts) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("environment", environment);
        if (opts != null) opts.forEach((k, v) -> {
            if (v != null) body.put(k, v);
        });
        return Transport.toMap(t.request("POST", "/v1/agents/" + Transport.seg(agentId) + "/environments", body, null, null));
    }

    /**
     * Promote this instance's settings to its sibling in {@code to}: per-field outcomes ({@code applied},
     * {@code approval_requested}, {@code unchanged}, {@code refused}; {@code would_*} on {@code dryRun}).
     * Keys and budgets are never carried.
     */
    public Map<String, Object> promote(String agentId, String to, boolean dryRun) {
        return Transport.toMap(t.request("POST", "/v1/agents/" + Transport.seg(agentId) + "/promote",
                Map.of("to", to, "dry_run", dryRun), null, null));
    }

    public Agent create(AgentCreateParams params) {
        return t.convert(t.request("POST", "/v1/agents", params.toBody(), null, null), Agent.class);
    }

    /**
     * Register an agent and its credential ({@code POST /v1/agents/register}) as a map:
     * {@code name} and {@code owner_identity_id} are required; also {@code model},
     * {@code description}, {@code tags}, {@code monthly_budget_usd}, {@code rpm_limit},
     * {@code daily_limit_usd}, {@code allowed_models}, {@code environment} (a slug; Team/Enterprise) and {@code issue_credential}
     * ({@code false} registers it sealed). The raw {@code credential.api_key} is returned once.
     * Null values are dropped, so to ask for an unrestricted key leave {@code allowed_models} out
     * and set it in the console.
     */
    public Map<String, Object> register(Map<String, ?> body) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        body.forEach((k, v) -> {
            if (v != null) out.put(k, v);
        });
        return Transport.toMap(t.request("POST", "/v1/agents/register", out, null, null));
    }

    /** Runs an agent with the defaults: empty input, the agent's model, no waiting. */
    public Run run(String agentId) {
        return run(agentId, RunParams.defaults());
    }

    /**
     * Run an agent. Agents execute through the runs subsystem
     * ({@code POST /v1/runs} with an {@code agent_id}), which routes back
     * through the same governed chokepoint (budget re-gated per model hop,
     * metered, audited). With {@code waitForCompletion} this blocks, polling
     * until the run is terminal.
     */
    public Run run(String agentId, RunParams params) {
        Run run = runs.create(agentId, params.input, params.model);
        if (params.waitForCompletion && !run.isTerminal()) {
            return runs.waitFor(run.getId(), params.timeout, params.pollInterval);
        }
        return run;
    }

    /**
     * One governed, grounded answer ({@code POST /v1/agents/{id}/run}): the cited
     * answer as a map.
     */
    public Map<String, Object> run(String agentId, MessageRunParams params) {
        return Transport.toMap(t.request("POST", messagePath(agentId), params.toBody(false), null, sessionHeader(params)));
    }

    /**
     * As {@link #run(String, MessageRunParams)} with {@code stream: true}: the
     * server's SSE events, in order. A budget 402 raises before the stream opens.
     */
    public AgentRunStream runStream(String agentId, MessageRunParams params) {
        return new AgentRunStream(t.streamSse("POST", messagePath(agentId), params.toBody(true), null,
                sessionHeader(params), true));
    }

    private static String taskPath(String callee, String taskId) {
        return "/v1/agents/" + Transport.seg(callee) + "/tasks/" + Transport.seg(taskId);
    }

    private static String resultPath(String taskId) {
        return "/v1/agents/me/tasks/" + Transport.seg(taskId) + "/result";
    }

    private static String messagePath(String agentId) {
        return "/v1/agents/" + Transport.seg(agentId) + "/run";
    }

    private static Map<String, String> sessionHeader(MessageRunParams p) {
        Map<String, String> h = new HashMap<>();
        h.put(Trace.SESSION_HEADER, p.session);
        return h;
    }

    // --- Agent -> agent through the door (A2A tasks) ---------------------------

    // The task a serve() handler is working on: calls it makes to other agents
    // default to that task as their parent, so loop and depth checks see the chain.
    private static final ThreadLocal<String> SERVING_CALL = new ThreadLocal<>();

    /** Open a text task on another agent, waiting up to 30s for an answer. */
    public Task call(String callee, String text) {
        return call(callee, CallParams.text(text).build());
    }

    /**
     * Open a task on another agent, through the door (A2A {@code SendMessage}).
     *
     * <p>Requires an AGENT credential bound to {@code callee} (an agent id or
     * name) by an operator — the control plane refuses otherwise, with one
     * collapsed {@code not_permitted} whatever the reason. The callee runs
     * wherever it runs: the door relays to its endpoint, or the callee's own
     * {@link #serve} loop claims the task. Blocks up to {@code wait} for an
     * answer ({@code completed}, {@code failed}, or a question —
     * {@code input_required}); a task still {@code working} is returned as-is
     * and can be polled with {@link #task}. Answer a question by calling again
     * with the task's {@code contextId}. Inside a {@link #serve} handler the
     * parent defaults to the task being served; an empty {@code parentCallId}
     * means none.
     */
    public Task call(String callee, CallParams params) {
        Map<String, String> headers = new HashMap<>();
        String parent = params.parentCallId != null ? params.parentCallId : SERVING_CALL.get();
        headers.put(Trace.PARENT_CALL_HEADER, parent == null || parent.isEmpty() ? null : parent);
        JsonNode resp = t.request("POST", "/v1/agents/" + Transport.seg(callee) + "/tasks", params.toBody(),
                Map.of("wait", Transport.seconds(params.wait)), headers, params.wait);
        return t.convert(resp, Task.class);
    }

    /** Read a task you opened or were asked to do (A2A {@code GetTask}), without waiting. */
    public Task task(String callee, String taskId) {
        return task(callee, taskId, Duration.ZERO);
    }

    /** Read a task, long-polling up to {@code wait} for it to change. */
    public Task task(String callee, String taskId, Duration wait) {
        JsonNode resp = t.request("GET", taskPath(callee, taskId), null,
                Map.of("wait", Transport.seconds(wait)), null, wait);
        return t.convert(resp, Task.class);
    }

    /** Cancel a task you opened (A2A {@code CancelTask}). Idempotent. */
    public Task cancel(String callee, String taskId) {
        return t.convert(t.request("POST", taskPath(callee, taskId) + "/cancel", null, null, null),
                Task.class);
    }

    // --- The callee side: pull delivery ------------------------------------------

    /** Claim the next task opened on THIS agent, long-polling up to 20s. */
    public Task nextTask() {
        return nextTask(Duration.ofSeconds(20));
    }

    /**
     * Claim the next task opened on THIS agent, long-polling up to
     * {@code wait}. Null when there is none. The claim is exclusive: N replicas
     * polling at once each get a different task.
     */
    public Task nextTask(Duration wait) {
        JsonNode resp = t.request("GET", "/v1/agents/me/tasks/next", null,
                Map.of("wait", Transport.seconds(wait)), null, wait);
        if (resp == null || resp.isNull() || (resp.isObject() && resp.isEmpty())) return null;
        return t.convert(resp, Task.class);
    }

    /** Finish, pause, or fail a task this agent claimed. */
    public Task reply(String taskId, TaskReply reply) {
        return t.convert(t.request("POST", resultPath(taskId), reply.toMap(), null, null),
                Task.class);
    }

    /** {@link #serve(TaskHandler, ServeOptions)} with the defaults: 20s polls, forever. */
    public int serve(TaskHandler handler) {
        return serve(handler, ServeOptions.defaults());
    }

    /**
     * Run this agent as a callee: claim tasks, hand each to {@code handler},
     * post its reply. Blocks; returns how many tasks were handled.
     *
     * <p>No inbound port is needed — this is a pull loop against the door.
     * {@code stop} is polled between tasks for a clean shutdown; an interrupt
     * of the serving thread also ends the loop. A heartbeat goes out when the
     * task is claimed and then on {@link ServeOptions#heartbeat}. A reply
     * refused because the task already ended is logged and skipped.
     */
    public int serve(TaskHandler handler, ServeOptions options) {
        int handled = 0;
        while (options.maxTasks == null || handled < options.maxTasks) {
            if (options.stop != null && options.stop.getAsBoolean()) break;
            if (Thread.currentThread().isInterrupted()) break;
            Task task = nextTask(options.wait);
            if (task == null) continue;
            TaskReply reply;
            ScheduledExecutorService beat = startHeartbeat(task.getId(), options.heartbeat);
            SERVING_CALL.set(task.getCallId());
            try {
                reply = coerceReply(task, handler.handle(task));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                reply = task.fail("InterruptedException: " + e.getMessage());
            } catch (Exception e) {
                // A failing handler fails the task, not the loop.
                reply = task.fail(e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                SERVING_CALL.remove();
                if (beat != null) beat.shutdownNow();
            }
            try {
                reply(task.getId(), reply);
            } catch (ConflictException | NotFoundException e) {
                System.getLogger("forgebench").log(System.Logger.Level.WARNING,
                        "forgebench: task " + task.getId() + " ended before its reply was recorded: " + e.getMessage());
            }
            handled++;
        }
        return handled;
    }

    /** Posts {@code state: working} for one task at once, then on a timer, until the task is gone or ended. */
    private ScheduledExecutorService startHeartbeat(String taskId, Duration every) {
        if (every == null || every.isZero() || every.isNegative()) return null;
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread th = new Thread(r, "forgebench-heartbeat-" + taskId);
            th.setDaemon(true);
            return th;
        });
        long ms = every.toMillis();
        String path = resultPath(taskId);
        Runnable beat = () -> t.request("POST", path, Map.of("state", "working"), null, null);
        try {
            beat.run();  // at claim, before the handler: tells the door this worker heartbeats
        } catch (ConflictException | NotFoundException | ValidationException e) {
            exec.shutdown();
            return exec;
        } catch (Exception e) {
            // a transient failure; the next beat retries
        }
        exec.scheduleAtFixedRate(() -> {
            try {
                beat.run();
            } catch (ConflictException | NotFoundException | ValidationException e) {
                exec.shutdown();
            } catch (Exception e) {
                // a transient failure; the next beat retries
            }
        }, ms, ms, TimeUnit.MILLISECONDS);
        return exec;
    }

    @SuppressWarnings("unchecked")
    static TaskReply coerceReply(Task task, Object out) {
        if (out instanceof TaskReply) return (TaskReply) out;
        if (out == null) return task.done("");
        if (out instanceof String) return task.done((String) out);
        if (out instanceof Map) return task.done((Map<String, Object>) out);
        if (out instanceof List) return task.done(null, null, (List<Map<String, Object>>) out, "response");
        return task.done(String.valueOf(out));
    }
}
