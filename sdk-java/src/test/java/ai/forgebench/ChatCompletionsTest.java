package ai.forgebench;

import ai.forgebench.errors.ApiException;
import ai.forgebench.errors.AuthenticationException;
import ai.forgebench.errors.BudgetExceededException;
import ai.forgebench.errors.TokenCapExceededException;
import ai.forgebench.errors.ForgebenchConnectionException;
import ai.forgebench.errors.PermissionDeniedException;
import ai.forgebench.errors.ServerException;
import ai.forgebench.types.ChatCompletion;
import ai.forgebench.types.ChatCompletionChunk;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Offline tests for the chat surface, against a scripted local control plane.
 * They mirror the Python SDK's chat tests: request shaping (auth header, no
 * invented credentials), response parsing, typed error mapping (notably 402),
 * SSE streaming, trace/lineage correlation, and retries.
 */
class ChatCompletionsTest {
    private static final String KEY = "sk_test_abc123";
    private static final String PATH = "/v1/chat/completions";
    private static final ObjectMapper M = new ObjectMapper();

    private MockServer server;

    @BeforeEach
    void start() throws Exception {
        server = new MockServer();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private Forgebench client() {
        return Forgebench.builder().apiKey(KEY).baseUrl(server.baseUrl()).maxRetries(0).build();
    }

    private static ChatCompletionRequest hi() {
        return ChatCompletionRequest.builder().addMessage(ChatMessage.user("hi")).build();
    }

    private static String chatBody(String extraFields) {
        return "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\",\"created\":1700000000,"
                + "\"model\":\"mock-gpt\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                + "\"content\":\"Hello from the Forgebench mock model.\"},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":7,\"total_tokens\":12}" + extraFields + "}";
    }

    private JsonNode lastBody() throws Exception {
        return M.readTree(server.last().body);
    }

    @Test
    void chatCompletionSendsAuthAndParsesResponse() throws Exception {
        server.on(PATH, MockServer.json(200, chatBody("")));
        ChatCompletion resp = client().chat().completions().create(
                ChatCompletionRequest.builder().model("mock-gpt").addMessage(ChatMessage.user("hi")).build());

        assertEquals("Bearer " + KEY, server.last().header("Authorization"));
        assertTrue(server.last().header("User-Agent").startsWith("forgebench-sdk-java/"));
        JsonNode body = lastBody();
        assertEquals("mock-gpt", body.get("model").asText());
        assertFalse(body.get("stream").asBoolean());
        assertEquals("user", body.at("/messages/0/role").asText());
        assertEquals("hi", body.at("/messages/0/content").asText());
        assertEquals("Hello from the Forgebench mock model.", resp.getChoices().get(0).getMessage().getContent());
        assertEquals("Hello from the Forgebench mock model.", resp.getContent());
        assertEquals("stop", resp.getChoices().get(0).getFinishReason());
        assertEquals(12, resp.getUsage().getTotalTokens());
        assertEquals(5, resp.getUsage().getPromptTokens());
    }

    @Test
    void sdkNeverInventsProviderCredentials() throws Exception {
        server.on(PATH, MockServer.json(200, chatBody("")));
        client().chat().completions().create(hi());
        JsonNode body = lastBody();
        assertFalse(body.has("api_key"));
        assertFalse(body.has("api_base"));
        assertFalse(body.has("trace_id"));
        assertFalse(body.has("temperature"));
        assertFalse(body.has("max_tokens"));
    }

    @Test
    void optionalParamsAreSentWhenSet() throws Exception {
        server.on(PATH, MockServer.json(200, chatBody("")));
        client().chat().completions().create(hi().toBuilder().temperature(0.2).maxTokens(64).build());
        JsonNode body = lastBody();
        assertEquals(0.2, body.get("temperature").asDouble());
        assertEquals(64, body.get("max_tokens").asInt());
    }

    @Test
    void promptIsSentWithoutMessagesAndSurvivesExtraBody() throws Exception {
        server.on(PATH, MockServer.json(200, chatBody("")));
        ChatCompletionRequest req = ChatCompletionRequest.builder()
                .model("gpt-4o")
                .prompt("claims-summary", "production", null, Map.of("claim", "C-1"))
                .extraBody(Map.of("metadata", Map.of("k", "v")))
                .build();
        client().chat().completions().create(req);
        JsonNode body = lastBody();
        assertEquals("claims-summary", body.at("/prompt/id").asText());
        assertEquals("production", body.at("/prompt/label").asText());
        assertEquals("C-1", body.at("/prompt/variables/claim").asText());
        assertFalse(body.has("messages"));
        assertEquals("v", body.at("/metadata/k").asText());
    }

    @Test
    void emptyMessagesWithPromptAreSentAsGiven() throws Exception {
        server.on(PATH, MockServer.json(200, chatBody("")));
        ChatCompletionRequest req = ChatCompletionRequest.builder()
                .model("gpt-4o")
                .prompt("claims-summary", null, null, Map.of())
                .messages(List.of())
                .build();
        client().chat().completions().create(req);
        JsonNode body = lastBody();
        assertTrue(body.get("messages").isArray());
        assertEquals(0, body.get("messages").size());
    }

    @Test
    void emptyMessagesWithoutPromptAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> ChatCompletionRequest.builder().model("gpt-4o").messages(List.of()).build());
    }

    @Test
    void budgetGateMapsTo402Exception() {
        server.on(PATH, MockServer.json(402, "{\"detail\":\"monthly budget exceeded\",\"code\":\"budget_exceeded\"}"));
        BudgetExceededException e = assertThrows(BudgetExceededException.class,
                () -> client().chat().completions().create(hi()));
        assertEquals(402, e.getStatusCode());
        assertEquals("budget_exceeded", e.getCode());
        assertTrue(e.getMessage().contains("budget"));
    }

    @Test
    void tokenCapMapsToBudgetSubclassWithFields() {
        server.on(PATH, MockServer.json(402, "{\"detail\":{\"code\":\"token_cap_exceeded\",\"message\":\"key daily token cap exceeded\","
                + "\"level\":\"key\",\"period\":\"daily\",\"scope_id\":\"k1\",\"limit_tokens\":1000,"
                + "\"used_tokens\":990,\"attempted_tokens\":50}}"));
        BudgetExceededException e = assertThrows(BudgetExceededException.class,
                () -> client().chat().completions().create(hi()));
        TokenCapExceededException t = (TokenCapExceededException) e;
        assertEquals("key", t.getLevel());
        assertEquals("daily", t.getPeriod());
        assertEquals("k1", t.getScopeId());
        assertEquals(Long.valueOf(1000L), t.getLimitTokens());
        assertEquals(Long.valueOf(990L), t.getUsedTokens());
        assertEquals(Long.valueOf(50L), t.getAttemptedTokens());
    }

    @Test
    void badKeyMapsTo401() {
        server.on(PATH, MockServer.json(401, "{\"detail\":\"invalid api key\"}"));
        AuthenticationException e = assertThrows(AuthenticationException.class,
                () -> client().chat().completions().create(hi()));
        assertEquals(401, e.getStatusCode());
        assertEquals("invalid api key", e.getMessage());
    }

    @Test
    void structuredErrorDetailIsUnwrapped() {
        server.on(PATH, MockServer.json(403,
                "{\"detail\":{\"message\":\"tool not permitted\",\"code\":\"tool_denied\"}}"));
        PermissionDeniedException e = assertThrows(PermissionDeniedException.class,
                () -> client().chat().completions().create(hi()));
        assertEquals("tool not permitted", e.getMessage());
        assertEquals("tool_denied", e.getCode());
    }

    @Test
    void nonJsonErrorBodyAndUnmappedStatus() {
        server.on(PATH, ex -> {
            ex.getResponseHeaders().set("x-request-id", "req-9");
            MockServer.send(ex, 418, "teapot", "text/plain");
        });
        ApiException e = assertThrows(ApiException.class, () -> client().chat().completions().create(hi()));
        assertEquals(ApiException.class, e.getClass());
        assertEquals(418, e.getStatusCode());
        assertEquals("teapot", e.getMessage());
        assertEquals("req-9", e.getRequestId());
    }

    @Test
    void streamingChatCompletion() {
        String sse = "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"mock-gpt\","
                + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hello\"},\"finish_reason\":null}]}\n\n"
                + ": keep-alive comment\n\n"
                + "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"mock-gpt\","
                + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\" world\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"mock-gpt\","
                + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        server.on(PATH, MockServer.sse(sse));

        List<ChatCompletionChunk> chunks = new ArrayList<>();
        try (ChatCompletionStream stream = client().chat().completions().createStream(hi())) {
            stream.forEach(chunks::add);
        }
        String text = chunks.stream()
                .map(c -> c.getChoices().get(0).getDelta().getContent())
                .filter(s -> s != null)
                .collect(Collectors.joining());
        assertEquals("Hello world", text);
        assertEquals(3, chunks.size());
        assertEquals("stop", chunks.get(2).getChoices().get(0).getFinishReason());
        assertTrue(server.last().body.contains("\"stream\":true"));
        assertEquals("text/event-stream", server.last().header("Accept"));
    }

    @Test
    void streamingSendsParentCallHeaderAndExposesCallId() {
        server.on(PATH, ex -> {
            ex.getResponseHeaders().set("X-Call-Id", "call_child_456");
            MockServer.send(ex, 200, "data: {\"id\":\"c1\",\"created\":1,\"model\":\"mock-gpt\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n", "text/event-stream");
        });
        try (ChatCompletionStream stream = client().chat().completions().createStream(
                hi().toBuilder().parentCallId("call_root_123").build())) {
            assertEquals("call_child_456", stream.getCallId());
            List<ChatCompletionChunk> chunks = stream.stream().collect(Collectors.toList());
            assertEquals("hi", chunks.get(0).getChoices().get(0).getDelta().getContent());
        }
        assertEquals("call_root_123", server.last().header("X-Parent-Call"));
    }

    @Test
    void streamedToolCallFragmentsSurviveOnTheDelta() {
        server.on(PATH, MockServer.sse(
                "data: {\"id\":\"c\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\","
                + "\"tool_calls\":[{\"index\":0,\"id\":\"tc_1\",\"type\":\"function\",\"function\":{\"name\":\"query_docs\",\"arguments\":\"{\\\"q\"}}]}}]}\n\n"
                + "data: {\"id\":\"c\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{"
                + "\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"uery\\\":\\\"x\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n"));
        List<ChatCompletionChunk> chunks;
        try (ChatCompletionStream stream = client().chat().completions().createStream(hi())) {
            chunks = stream.stream().collect(Collectors.toList());
        }
        List<Map<String, Object>> first = chunks.get(0).getChoices().get(0).getDelta().getToolCalls();
        assertEquals("tc_1", first.get(0).get("id"));
        assertEquals(0, first.get(0).get("index"));
        @SuppressWarnings("unchecked")
        Map<String, Object> fn = (Map<String, Object>) chunks.get(1).getChoices().get(0).getDelta().getToolCalls().get(0).get("function");
        assertEquals("uery\":\"x\"}", fn.get("arguments"));
        assertNull(chunks.get(1).getChoices().get(0).getDelta().getContent());
    }

    @Test
    void streamingErrorRaisesBeforeAnyChunk() {
        server.on(PATH, MockServer.json(402, "{\"detail\":\"monthly budget exceeded\",\"code\":\"budget_exceeded\"}"));
        BudgetExceededException e = assertThrows(BudgetExceededException.class,
                () -> client().chat().completions().createStream(hi()));
        assertEquals("budget_exceeded", e.getCode());
    }

    @Test
    void stalledStreamHitsOverallDeadline() {
        server.on(PATH, ex -> {
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            OutputStream os = ex.getResponseBody();
            try {
                // A live connection that keeps trickling comments but never
                // sends an event or ends.
                for (int i = 0; i < 50; i++) {
                    os.write(": ping\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    Thread.sleep(100);
                }
            } catch (Exception ignored) {
                // client hung up — expected
            }
        });
        Forgebench client = Forgebench.builder().apiKey(KEY).baseUrl(server.baseUrl()).maxRetries(0)
                .streamTimeout(Duration.ofMillis(500)).build();
        long started = System.nanoTime();
        ForgebenchConnectionException e = assertThrows(ForgebenchConnectionException.class, () -> {
            try (ChatCompletionStream stream = client.chat().completions().createStream(hi())) {
                stream.forEach(c -> { });
            }
        });
        assertTrue(e.getMessage().contains("overall timeout"), e.getMessage());
        assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 4000);
    }

    @Test
    void parentCallIdSentAsHeaderOnlyWhenSet() {
        server.on(PATH, MockServer.json(200, chatBody("")));
        client().chat().completions().create(hi().toBuilder().parentCallId("call_root_123").build());
        assertEquals("call_root_123", server.last().header("X-Parent-Call"));

        client().chat().completions().create(hi());
        assertNull(server.last().header("X-Parent-Call"));
    }

    @Test
    void traceIdSentWhenSuppliedAndLineageReadBack() throws Exception {
        server.on(PATH, MockServer.json(200, chatBody(",\"trace_id\":\"t-server\",\"call_id\":\"call_1\",\"x_new\":7")));
        String trace = Trace.newTraceId();
        ChatCompletion resp = client().chat().completions().create(hi().toBuilder().traceId(trace).build());
        assertEquals(trace, lastBody().get("trace_id").asText());
        assertEquals("t-server", resp.getTraceId());
        assertEquals("call_1", resp.getCallId());
        assertEquals(7, resp.getExtra().get("x_new"));
    }

    @Test
    void newTraceIdIs32HexChars() {
        String id = Trace.newTraceId();
        assertTrue(id.matches("[0-9a-f]{32}"), id);
        assertFalse(id.equals(Trace.newTraceId()));
    }

    @Test
    void toolLoopMessagesKeepTheirIds() throws Exception {
        server.on(PATH, MockServer.json(200, "{\"id\":\"c\",\"created\":1,\"model\":\"mock-gpt\",\"choices\":[{\"index\":0,"
                + "\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"tc_1\",\"type\":\"function\","
                + "\"function\":{\"name\":\"mcp_papers_search\",\"arguments\":\"{\\\"query\\\":\\\"cell\\\"}\"}}]},"
                + "\"finish_reason\":\"tool_calls\"}],\"usage\":{},\"call_id\":\"call_1\"}"));

        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("type", "function");
        tool.put("function", Map.of("name", "mcp_papers_search", "parameters", Map.of("type", "object")));
        ChatCompletion first = client().chat().completions().create(hi().toBuilder().tools(List.of(tool)).build());
        assertEquals("mcp_papers_search", lastBody().at("/tools/0/function/name").asText());

        List<Map<String, Object>> toolCalls = first.getChoices().get(0).getMessage().getToolCalls();
        assertEquals("tc_1", toolCalls.get(0).get("id"));
        assertNull(first.getContent());

        client().chat().completions().create(hi().toBuilder()
                .addMessage(ChatMessage.assistant(null, toolCalls))
                .addMessage(ChatMessage.tool("tc_1", "mcp_papers_search", "{\"hits\":[]}"))
                .parentCallId(first.getCallId())
                .build());
        JsonNode body = lastBody();
        JsonNode assistant = body.at("/messages/1");
        assertTrue(assistant.get("content").isNull(), "null content must stay null, not \"None\"/\"null\"");
        assertEquals("tc_1", assistant.at("/tool_calls/0/id").asText());
        JsonNode toolMsg = body.at("/messages/2");
        assertEquals("tool", toolMsg.get("role").asText());
        assertEquals("tc_1", toolMsg.get("tool_call_id").asText());
        assertEquals("mcp_papers_search", toolMsg.get("name").asText());
    }

    @Test
    void mapMessagesAndExtraBodyPassthrough() throws Exception {
        server.on(PATH, MockServer.json(200, chatBody("")));
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "user");
        msg.put("content", 42); // non-string, non-list content is sent as text
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("tool_choice", "auto");
        extra.put("model", "should-not-win");
        client().chat().completions().create(ChatCompletionRequest.builder()
                .model("mock-gpt").addMessage(msg).extraBody(extra).build());
        JsonNode body = lastBody();
        assertEquals("42", body.at("/messages/0/content").asText());
        assertTrue(body.at("/messages/0/content").isTextual());
        assertEquals("auto", body.get("tool_choice").asText());
        assertEquals("mock-gpt", body.get("model").asText());
    }

    @Test
    void emptyMessagesRejected() {
        assertThrows(IllegalArgumentException.class, () -> ChatCompletionRequest.builder().build());
    }

    // --- retries: reads and keyed chat calls retry on 5xx, other writes never ---

    private static MockServer.Responder busy(int status) {
        return ex -> {
            ex.getResponseHeaders().set("Retry-After", "0");
            MockServer.send(ex, status, "{\"detail\":\"busy\"}", "application/json");
        };
    }

    private Forgebench retrying(int maxRetries) {
        return Forgebench.builder().apiKey(KEY).baseUrl(server.baseUrl()).maxRetries(maxRetries).build();
    }

    @Test
    void aReadRetriesATransientStatusThenSucceeds() {
        server.on("/v1/agents", busy(503), MockServer.json(200, "[]"));
        assertEquals(0, retrying(2).agents().list().size());
        assertEquals(2, server.requests.size());
    }

    @Test
    void exhaustedReadRetriesSurfaceTheServerError() {
        server.on("/v1/agents", busy(503));
        ServerException e = assertThrows(ServerException.class, () -> retrying(1).agents().list());
        assertEquals(503, e.getStatusCode());
        assertEquals(2, server.requests.size());
    }

    private List<String> keys() {
        synchronized (server.requests) {
            return server.requests.stream().map(r -> r.header("Idempotency-Key")).collect(Collectors.toList());
        }
    }

    private static void assertOneUuidKey(List<String> keys, int requests) {
        assertEquals(requests, keys.size());
        assertTrue(keys.get(0).matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"), keys.get(0));
        assertEquals(1, new java.util.HashSet<>(keys).size(), "one key across the retries: " + keys);
    }

    @Test
    void aChatCallIsRetriedOnA5xxWithTheSameIdempotencyKey() {
        for (int status : new int[] {500, 502, 503, 504}) {
            server.reset(PATH);
            server.requests.clear();
            server.on(PATH, busy(status), MockServer.json(200, chatBody("")));
            assertEquals(12, retrying(2).chat().completions().create(hi()).getUsage().getTotalTokens());
            assertOneUuidKey(keys(), 2);
        }
    }

    @Test
    void eachChatCallGetsANewIdempotencyKey() {
        server.on(PATH, MockServer.json(200, chatBody("")));
        Forgebench client = retrying(2);
        client.chat().completions().create(hi());
        client.chat().completions().create(hi());
        List<String> keys = keys();
        assertEquals(2, keys.size());
        assertFalse(keys.get(0).equals(keys.get(1)));
    }

    @Test
    void aCallerSuppliedIdempotencyKeyIsKeptOnEveryRetry() {
        server.on(PATH, busy(503), MockServer.json(200, chatBody("")));
        ChatCompletionRequest req = hi().toBuilder().idempotencyKey("mine-1").build();
        retrying(2).chat().completions().create(req);
        assertEquals(List.of("mine-1", "mine-1"), keys());
        assertNull(req.toBuilder().build().getIdempotencyKey(), "the next turn is another call");
    }

    private static MockServer.Responder conflict(String code, String retryAfter) {
        return ex -> {
            ex.getResponseHeaders().set("Retry-After", retryAfter);
            MockServer.send(ex, 409, "{\"detail\":{\"code\":\"" + code + "\",\"message\":\"x\"}}", "application/json");
        };
    }

    @Test
    void anInFlightConflictIsRetriedWithTheSameKeyAfterRetryAfter() {
        server.on(PATH, conflict("idempotency_key_in_flight", "1"), MockServer.json(200, chatBody("")));
        long started = System.nanoTime();
        assertEquals(12, retrying(2).chat().completions().create(hi()).getUsage().getTotalTokens());
        assertTrue((System.nanoTime() - started) / 1_000_000 >= 950, "waited the Retry-After");
        assertOneUuidKey(keys(), 2);
    }

    @Test
    void aCompletedOrReusedConflictIsNeverRetriedAndCarriesTheKey() {
        for (String code : new String[] {"idempotency_key_completed", "idempotency_key_reused"}) {
            server.reset(PATH);
            server.requests.clear();
            server.on(PATH, conflict(code, "0"), MockServer.json(200, chatBody("")));
            ai.forgebench.errors.ConflictException e = assertThrows(ai.forgebench.errors.ConflictException.class,
                    () -> retrying(2).chat().completions().create(hi()));
            assertEquals(code, e.getCode());
            assertEquals(1, server.requests.size(), code);
            assertEquals(keys().get(0), e.getIdempotencyKey());
        }
    }

    @Test
    void anInFlightConflictPastMaxRetriesSurfacesWithTheKey() {
        server.on(PATH, conflict("idempotency_key_in_flight", "0"), conflict("idempotency_key_in_flight", "0"));
        ChatCompletionRequest req = hi().toBuilder().idempotencyKey("mine-2").build();
        ai.forgebench.errors.ConflictException e = assertThrows(ai.forgebench.errors.ConflictException.class,
                () -> retrying(1).chat().completions().create(req));
        assertEquals("idempotency_key_in_flight", e.getCode());
        assertEquals("mine-2", e.getIdempotencyKey());
        assertEquals(List.of("mine-2", "mine-2"), keys());
    }

    @Test
    void aStreamedConflictCarriesTheKey() {
        server.on(PATH, conflict("idempotency_key_reused", "0"));
        ai.forgebench.errors.ConflictException e = assertThrows(ai.forgebench.errors.ConflictException.class,
                () -> retrying(2).chat().completions().createStream(hi()));
        assertEquals(1, server.requests.size());
        assertEquals(keys().get(0), e.getIdempotencyKey());
    }

    @Test
    void aClientWideDefaultIdempotencyKeyIsNeverShared() {
        Transport.WARNED_DEFAULT_KEY.set(false);
        java.util.logging.Logger log = java.util.logging.Logger.getLogger("forgebench");
        List<String> warnings = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Handler h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) { warnings.add(r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        log.addHandler(h);
        try {
            server.on(PATH, MockServer.json(200, chatBody("")));
            Forgebench client = Forgebench.builder().apiKey(KEY).baseUrl(server.baseUrl()).maxRetries(0)
                    .defaultHeader("idempotency-key", "shared").build();
            client.chat().completions().create(hi());
            client.chat().completions().create(hi());
            client.chat().completions().create(hi().toBuilder().idempotencyKey("per-call").build());
            Forgebench.builder().apiKey(KEY).baseUrl(server.baseUrl()).defaultHeader("Idempotency-Key", "x").build();
            List<String> keys = keys();
            assertTrue(keys.get(0).matches("[0-9a-f-]{36}"), keys.get(0));
            assertTrue(keys.get(1).matches("[0-9a-f-]{36}"), keys.get(1));
            assertFalse(keys.get(0).equals(keys.get(1)));
            assertEquals("per-call", keys.get(2));
            assertEquals(1, warnings.stream().filter(m -> m.contains("Idempotency-Key")).count(), warnings.toString());
        } finally {
            log.removeHandler(h);
        }
    }

    @Test
    void otherRequestsCarryNoIdempotencyKey() {
        server.on("/v1/agents", MockServer.json(200, "[]"));
        retrying(2).agents().list();
        assertNull(server.last().header("Idempotency-Key"));
    }

    @Test
    void aChatCallIsRetriedOnA429TheServerRefusedBeforeDoingAnything() {
        server.on(PATH, busy(429), MockServer.json(200, chatBody("")));
        assertEquals(12, retrying(2).chat().completions().create(hi()).getUsage().getTotalTokens());
        assertEquals(2, server.requests.size());
    }

    @Test
    void aChatCallIsRetriedWithItsKeyWhenTheConnectionDropsAfterItWasSent() {
        // The server read the whole request (and might have billed it), then the
        // connection died: the retry carries the same key, so it cannot bill twice.
        server.on(PATH, ex -> ex.close(), MockServer.json(200, chatBody("")));
        retrying(2).chat().completions().create(hi());
        assertOneUuidKey(keys(), 2);
    }

    @Test
    void anUnkeyedWriteIsNotRetriedWhenTheConnectionDropsAfterItWasSent() {
        server.on("/v1/agents", ex -> ex.close());
        Transport t = new Transport(KEY, server.baseUrl(), Duration.ofSeconds(5), Duration.ofSeconds(5), 2, null, null);
        assertThrows(ForgebenchConnectionException.class, () -> t.request("POST", "/v1/agents", Map.of(), null, null));
        assertEquals(1, server.requests.size());
    }

    @Test
    void aStreamedChatCallIsRetriedOnA5xxBeforeItOpensWithTheSameKey() {
        server.on(PATH, busy(503), MockServer.sse("data: [DONE]\n\n"));
        try (ChatCompletionStream s = retrying(2).chat().completions().createStream(hi())) {
            s.stream().count();
        }
        assertOneUuidKey(keys(), 2);
    }

    @Test
    void anUnkeyedPostStreamIsNotRetriedOnA5xx() {
        server.on("/v1/agents/a/runs", busy(503));
        Transport t = new Transport(KEY, server.baseUrl(), Duration.ofSeconds(5), Duration.ofSeconds(5), 2, null, null);
        assertThrows(ServerException.class, () -> t.streamSse("POST", "/v1/agents/a/runs", Map.of(), null, null));
        assertEquals(1, server.requests.size());
    }

    @Test
    void aChatCallIsRetriedWhenItCannotEvenConnect() {
        // Nothing listens on port 1: the request never left this machine, so a
        // retry is safe. With one retry the backoff (250-500ms, jittered) must have elapsed.
        // A short connect timeout keeps this fast where the port is filtered
        // rather than refused (a connect timeout is a connect failure too).
        Forgebench client = Forgebench.builder().apiKey(KEY).baseUrl("http://127.0.0.1:1")
                .timeout(Duration.ofSeconds(2)).maxRetries(1).build();
        long started = System.nanoTime();
        assertThrows(ForgebenchConnectionException.class, () -> client.chat().completions().create(hi()));
        assertTrue((System.nanoTime() - started) / 1_000_000 >= 240, "the connect failure was retried");
    }

    @Test
    void theRetryRuleByMethod() throws Exception {
        assertTrue(Transport.shouldRetryStatus("GET", false, 503));
        assertTrue(Transport.shouldRetryStatus("POST", false, 429));
        assertFalse(Transport.shouldRetryStatus("POST", false, 503));
        assertFalse(Transport.shouldRetryStatus("PATCH", false, 500));
        java.io.IOException refused = connectTo("http://127.0.0.1:1/");
        assertTrue(Transport.isConnectFailure(refused), "a refused connection is a connect failure: " + refused);
        assertTrue(Transport.shouldRetryError("POST", false, refused));
        java.io.IOException unknownHost = connectTo("http://no-such-host.invalid/");
        assertTrue(Transport.isConnectFailure(unknownHost), "an unknown host is a connect failure: " + unknownHost);
        assertTrue(Transport.isConnectFailure(new javax.net.ssl.SSLHandshakeException("handshake failed")));
        // A plain SSLException can come after the request was sent: not counted.
        assertFalse(Transport.isConnectFailure(new javax.net.ssl.SSLException("record overflow")));
        assertFalse(Transport.shouldRetryError("POST", false, new java.io.IOException("Connection reset")));
        assertTrue(Transport.shouldRetryError("GET", false, new java.io.IOException("Connection reset")));
    }

    /** The real exception java.net.http throws for {@code url}. */
    private static java.io.IOException connectTo(String url) throws InterruptedException {
        try {
            java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding());
            throw new AssertionError("expected " + url + " to be unreachable");
        } catch (java.io.IOException e) {
            return e;
        }
    }

    @Test
    void unreachableServerIsAConnectionError() {
        Forgebench client = Forgebench.builder().apiKey(KEY).baseUrl("http://127.0.0.1:1").maxRetries(0).build();
        assertThrows(ForgebenchConnectionException.class, () -> client.chat().completions().create(hi()));
    }

    @Test
    void defaultBaseUrlIsProduction() {
        Forgebench client = Forgebench.builder().apiKey(KEY).env(k -> null).build();
        assertEquals("https://api.forgebench.ai/", client.getBaseUrl());
    }

    @Test
    void baseUrlAndKeyFromEnv() {
        server.on(PATH, MockServer.json(200, chatBody("")));
        Map<String, String> env = Map.of("FORGEBENCH_BASE_URL", server.baseUrl() + "/", "FORGEBENCH_API_KEY", "sk_env");
        Forgebench client = Forgebench.builder().env(env::get).maxRetries(0).build();
        assertEquals(server.baseUrl() + "/", client.getBaseUrl());
        client.chat().completions().create(hi());
        assertEquals("Bearer sk_env", server.last().header("Authorization"));
    }
}
