package ai.forgebench;

import ai.forgebench.tracing.Tracing;
import ai.forgebench.tracing.TracingConfig;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Client for the Forgebench control plane.
 *
 * <pre>{@code
 * Forgebench client = Forgebench.builder().apiKey("sk_...").build();
 * ChatCompletion resp = client.chat().completions().create(
 *     ChatCompletionRequest.builder()
 *         .model("mock-gpt")
 *         .addMessage(ChatMessage.user("Prove the governed path works."))
 *         .build());
 * System.out.println(resp.getContent());
 * }</pre>
 *
 * <p>The API key defaults to the {@code FORGEBENCH_API_KEY} environment
 * variable and the base URL to {@code FORGEBENCH_BASE_URL} (falling back to
 * the production control plane at https://api.forgebench.ai), so
 * {@code Forgebench.builder().build()} works in production and local dev only
 * needs {@code .baseUrl("http://localhost:8000")}.
 *
 * <p>A workspace with its own data plane has two addresses: {@code baseUrl} is the plane (model calls, tools,
 * traces) and {@code controlUrl} ({@code FORGEBENCH_CONTROL_URL}) the control plane, for the methods only it serves.
 *
 * <p>The client also carries the tracing API ({@link #tracing()}): steps are
 * recorded with this client's key and sent in the background.
 *
 * <p>Thread-safe: share one client across threads.
 */
public final class Forgebench implements AutoCloseable {
    private static final String OBSERVATIONS_BATCH_PATH = "/v1/observations/batch";

    private final Transport transport;
    private final Tracing tracing;
    private final Chat chat;
    private final Agents agents;
    private final Runs runs;
    private final AgentTools agentTools;
    private final Account account;
    private final Audio audio;
    private final Voice voice;
    private final Workflows workflows;
    private final Environments environments;

    private Forgebench(Builder b) {
        String apiKey = b.apiKey != null ? b.apiKey : b.env.apply("FORGEBENCH_API_KEY");
        String baseUrl = b.baseUrl;
        if (baseUrl == null || baseUrl.isEmpty()) baseUrl = b.env.apply("FORGEBENCH_BASE_URL");
        Addresses.requireBaseUrl(baseUrl, b.controlUrl, b.env.apply("FORGEBENCH_CONTROL_URL"));
        if (baseUrl == null || baseUrl.isEmpty()) baseUrl = Transport.DEFAULT_BASE_URL;
        String controlUrl = b.controlUrl;
        if (controlUrl == null || controlUrl.isEmpty()) controlUrl = b.env.apply("FORGEBENCH_CONTROL_URL");
        this.transport = new Transport(apiKey, baseUrl, controlUrl, b.timeout, b.streamTimeout, b.maxRetries,
                b.defaultHeaders, b.httpClient);
        TracingConfig tracingConfig = b.tracing != null ? b.tracing : TracingConfig.fromEnv(b.env);
        this.tracing = new Tracing(tracingConfig,
                // Re-sending a batch is harmless (steps are stored by id), so a
                // transient 5xx or dropped connection is retried, not lost.
                payload -> transport.requestIdempotent("POST", OBSERVATIONS_BATCH_PATH, payload));
        this.chat = new Chat(transport, tracing);
        this.runs = new Runs(transport);
        this.agents = new Agents(transport, runs);
        this.agentTools = new AgentTools(transport);
        this.account = new Account(transport);
        this.audio = new Audio(transport);
        this.voice = new Voice(transport);
        this.workflows = new Workflows(transport);
        this.environments = new Environments(transport);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** The resolved base URL, normalized with a single trailing slash. */
    public String getBaseUrl() {
        return transport.baseUrl();
    }

    public Chat chat() {
        return chat;
    }

    /** Agents: registry, runs, and agent-to-agent tasks (call / serve). */
    public Agents agents() {
        return agents;
    }

    public Runs runs() {
        return runs;
    }

    /** This agent's tool allowlist, and reporting what its tools returned. */
    public AgentTools agentTools() {
        return agentTools;
    }

    /** Transcription and Speech Synthesis (governed audio calls). */
    public Audio audio() {
        return audio;
    }

    /**
     * A registered workflow driven with one api key per step; see {@link Workflow}.
     */
    public Workflow workflow(String slug, Map<String, String> keys) {
        return new Workflow(chat.completions(), slug, keys);
    }

    /** Workflows: groups of agents (steps) registered and observed together. */
    public Workflows workflows() {
        return workflows;
    }

    /** Environments (dev, staging, prod): the stages agents are placed in and promoted through. */
    public Environments environments() {
        return environments;
    }

    /** Voice governance admin: policy, Voice Assets, Consent Records. */
    public Voice voice() {
        return voice;
    }

    public Account account() {
        return account;
    }

    /** Record your agent's own steps as one nested trace. See {@link Tracing}. */
    public Tracing tracing() {
        return tracing;
    }

    /**
     * Send every finished step now. Long-running apps never need this; call it
     * before a short program exits (a JVM shutdown hook also flushes).
     */
    public boolean flush() {
        return tracing.flush(java.time.Duration.ofSeconds(5));
    }

    /** Shortcut for {@code account().whoami()} — verify auth + tenant. */
    public ai.forgebench.types.WhoAmI whoami() {
        return account.whoami();
    }

    /** Shortcut for {@code account().meteringSummary()} — budget state. */
    public ai.forgebench.types.MeteringSummary meteringSummary() {
        return account.meteringSummary();
    }

    /**
     * Sends what is left of the traces and stops the tracing sender.
     * {@link HttpClient} has no close before Java 21 and releases idle
     * connections on its own.
     */
    @Override
    public void close() {
        tracing.shutdown();
    }

    public static final class Builder {
        private String apiKey;
        private String baseUrl;
        private String controlUrl;
        private Duration timeout = Transport.DEFAULT_TIMEOUT;
        private Duration streamTimeout = Transport.DEFAULT_STREAM_TIMEOUT;
        private int maxRetries = Transport.DEFAULT_MAX_RETRIES;
        private final Map<String, String> defaultHeaders = new LinkedHashMap<>();
        private HttpClient httpClient;
        private UnaryOperator<String> env = System::getenv;
        private TracingConfig tracing;

        private Builder() {}

        /** An {@code sk_...} key. Defaults to {@code $FORGEBENCH_API_KEY}. */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /** Defaults to {@code $FORGEBENCH_BASE_URL}, then https://api.forgebench.ai. */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * The control plane, for the methods only it serves (agents, workflows, environments, voice admin ...)
         * when {@code baseUrl} is a data plane. Defaults to {@code $FORGEBENCH_CONTROL_URL}; unset, they go to
         * the base URL.
         */
        public Builder controlUrl(String controlUrl) {
            this.controlUrl = controlUrl;
            return this;
        }

        /** Connect timeout, time to response headers, and the per-read wait on a stream. Default 60s. */
        public Builder timeout(Duration timeout) {
            this.timeout = Objects.requireNonNull(timeout, "timeout");
            return this;
        }

        /** Overall wall-clock cap on one streamed call. Default 300s. */
        public Builder streamTimeout(Duration streamTimeout) {
            this.streamTimeout = Objects.requireNonNull(streamTimeout, "streamTimeout");
            return this;
        }

        /**
         * Bounded retries, honoring {@code Retry-After}. Default 2. Reads retry on
         * network errors and 429/500/502/503/504; writes (a chat call, an A2A
         * task, a tool report) only on a 429 or a failure to connect (refused,
         * unknown host, connect timeout, TLS handshake), so a call the server
         * may have processed is never billed twice. Trace batches, whose replay
         * is harmless, retry like reads.
         */
        public Builder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        /** A header sent on every request. */
        public Builder defaultHeader(String name, String value) {
            this.defaultHeaders.put(name, value);
            return this;
        }

        /** Tracing settings. Default: {@link TracingConfig#fromEnv()}. */
        public Builder tracing(TracingConfig tracing) {
            this.tracing = tracing;
            return this;
        }

        /** Bring your own {@link HttpClient} (proxy, SSL context, executor). */
        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = httpClient;
            return this;
        }

        // Tests only: the Python suite monkeypatches the environment; Java can't.
        Builder env(UnaryOperator<String> env) {
            this.env = env;
            return this;
        }

        public Forgebench build() {
            return new Forgebench(this);
        }

        /** The asynchronous client, on a daemon thread pool it owns. */
        public AsyncForgebench buildAsync() {
            return new AsyncForgebench(build(), null);
        }

        /** The asynchronous client, on your executor (left running on close). */
        public AsyncForgebench buildAsync(java.util.concurrent.ExecutorService executor) {
            return new AsyncForgebench(build(), java.util.Objects.requireNonNull(executor, "executor"));
        }
    }
}
