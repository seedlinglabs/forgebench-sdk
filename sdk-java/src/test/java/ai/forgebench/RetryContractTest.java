package ai.forgebench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpHeaders;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Cross-SDK retry contract (packages/sdk-contract/retry.json): same table in py and ts. */
class RetryContractTest {
    private static final JsonNode CONTRACT = load();

    private static JsonNode load() {
        try {
            return new ObjectMapper().readTree(Files.readString(Path.of("../sdk-contract/retry.json")));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Set<Integer> ints(String field) {
        Set<Integer> out = new HashSet<>();
        CONTRACT.get(field).forEach(n -> out.add(n.asInt()));
        return out;
    }

    private static IOException errorOf(String kind) {
        switch (kind) {
            case "connect": return new ConnectException("refused");
            case "timeout": return new HttpTimeoutException("request timed out");
            default: return new IOException("connection reset");
        }
    }

    @Test
    void statusTableMatchesTheContract() {
        for (JsonNode c : CONTRACT.get("status_cases")) {
            assertEquals(c.get("retry").asBoolean(),
                    Transport.shouldRetryStatus(c.get("method").asText(), c.get("idempotent").asBoolean(),
                            c.get("status").asInt()), c.toString());
        }
    }

    @Test
    void everyStatusFollowsTheContractRules() {
        Set<String> unsafeMethods = new HashSet<>();
        CONTRACT.get("unsafe_methods").forEach(n -> unsafeMethods.add(n.asText()));
        for (String method : List.of("GET", "PUT", "DELETE", "POST", "PATCH")) {
            for (boolean idempotent : new boolean[] {false, true}) {
                boolean unsafe = unsafeMethods.contains(method) && !idempotent;
                Set<Integer> allowed = ints(unsafe ? "unsafe_retry_statuses" : "retryable_statuses");
                for (int s = 100; s < 600; s++) {
                    assertEquals(allowed.contains(s), Transport.shouldRetryStatus(method, idempotent, s),
                            method + " idempotent=" + idempotent + " " + s);
                }
            }
        }
        assertEquals(CONTRACT.get("default_max_retries").asInt(), Transport.DEFAULT_MAX_RETRIES);
    }

    @Test
    void transportErrorTableMatchesTheContract() {
        for (JsonNode c : CONTRACT.get("error_cases")) {
            assertEquals(c.get("retry").asBoolean(),
                    Transport.shouldRetryError(c.get("method").asText(), c.get("idempotent").asBoolean(),
                            errorOf(c.get("error").asText())), c.toString());
        }
    }

    private static double[] bounds(int attempt) {
        JsonNode b = CONTRACT.get("backoff");
        double base = Math.min(b.get("base_ms").asDouble() * Math.pow(2, attempt), b.get("cap_ms").asDouble());
        return new double[] {base / 2, base};
    }

    @Test
    void backoffIsJitteredWithinTheContractBounds() {
        for (int attempt = 0; attempt < 7; attempt++) {
            double[] b = bounds(attempt);
            Set<Long> seen = new HashSet<>();
            for (int i = 0; i < 200; i++) {
                long ms = Transport.backoff(attempt).toMillis();
                assertTrue(ms >= Math.floor(b[0]) && ms <= b[1], "attempt " + attempt + ": " + ms);
                seen.add(ms);
            }
            assertTrue(seen.size() > 1, "jittered, not constant");
        }
    }

    @Test
    void retryAfterTableMatchesTheContract() {
        JsonNode ra = CONTRACT.get("retry_after");
        assertEquals(30, ra.get("max_seconds").asInt());
        for (JsonNode c : ra.get("cases")) {
            HttpHeaders h = HttpHeaders.of(Map.of("Retry-After", List.of(c.get("header").asText())), (k, v) -> true);
            Duration got = Transport.retryAfter(h, 1);
            if (c.get("seconds").isNull()) {
                double[] b = bounds(1);
                assertTrue(got.toMillis() >= b[0] && got.toMillis() <= b[1], c + " -> " + got);
            } else {
                assertEquals(Math.round(c.get("seconds").asDouble() * 1000), got.toMillis(), c.toString());
            }
        }
    }

    @Test
    void idempotencyKeyRoutesMatchTheContract() {
        JsonNode k = CONTRACT.get("idempotency_key");
        assertEquals(k.get("header").asText(), Transport.IDEMPOTENCY_KEY_HEADER);
        Set<String> paths = new HashSet<>();
        k.get("paths").forEach(n -> paths.add(n.asText()));
        assertEquals(paths, Transport.IDEMPOTENCY_KEY_PATHS);
        assertEquals(1, k.get("min_length").asInt());
        assertEquals(128, k.get("max_length").asInt());
        assertTrue(java.util.UUID.randomUUID().toString().length() <= k.get("max_length").asInt());
        for (JsonNode c : k.get("cases")) {
            assertEquals(c.get("key").asBoolean(),
                    Transport.mintsIdempotencyKey(c.get("method").asText(), c.get("path").asText()), c.toString());
        }
    }

    @Test
    void aKeyedPostRetriesLikeAnIdempotentWriteButNeverOnAConflict() throws Exception {
        JsonNode k = CONTRACT.get("idempotency_key");
        for (JsonNode p : k.get("paths")) {
            for (int status : new int[] {503, 409}) {
                try (MockServer server = new MockServer()) {
                    server.on(p.asText(), MockServer.json(status, "{}"), MockServer.json(200, "{}"));
                    Transport t = new Transport("sk_x", server.baseUrl(), Duration.ofSeconds(5), Duration.ofSeconds(5), 1, null, null);
                    try {
                        t.request("POST", p.asText(), Map.of(), null, null);
                    } catch (ai.forgebench.errors.ApiException e) {
                        assertEquals(409, e.getStatusCode());
                    }
                    assertEquals(status == 409 ? 1 : 2, server.requests.size(), p + " " + status);
                    Set<String> keys = new HashSet<>();
                    server.requests.forEach(r -> keys.add(r.header(k.get("header").asText())));
                    assertEquals(1, keys.size());
                    assertTrue(keys.iterator().next() != null);
                }
            }
        }
    }

    @Test
    void keyedRetryCasesMatchTheContract() throws Exception {
        JsonNode k = CONTRACT.get("idempotency_key");
        String header = k.get("header").asText();
        String path = "/v1/chat/completions";
        for (JsonNode c : k.get("retry_cases")) {
            JsonNode first = c.get("first");
            boolean timeout = first.has("error") && "timeout".equals(first.get("error").asText());
            try (MockServer server = new MockServer()) {
                MockServer.Responder firstResponder = timeout
                        ? ex -> {
                            try {
                                Thread.sleep(450);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            MockServer.send(ex, 200, "{}", "application/json");
                        }
                        : ex -> {
                            first.get("headers").fields().forEachRemaining(
                                    h -> ex.getResponseHeaders().set(h.getKey(), h.getValue().asText()));
                            MockServer.send(ex, first.get("status").asInt(), first.get("body").toString(), "application/json");
                        };
                server.on(path, firstResponder, MockServer.json(200, "{}"));
                Transport t = new Transport("sk_x", server.baseUrl(), Duration.ofMillis(300), Duration.ofSeconds(5), 1, null, null);
                long started = System.nanoTime();
                ai.forgebench.errors.ForgebenchException raised = null;
                try {
                    t.request("POST", path, Map.of(), null, null);
                } catch (ai.forgebench.errors.ForgebenchException e) {
                    raised = e;
                }
                long waitedMs = (System.nanoTime() - started) / 1_000_000;
                String name = c.get("name").asText();
                List<String> keys = new java.util.ArrayList<>();
                synchronized (server.requests) {
                    server.requests.forEach(r -> keys.add(r.header(header)));
                }
                assertEquals(c.get("retry").asBoolean() ? 2 : 1, keys.size(), name);
                assertTrue(keys.get(0) != null && new HashSet<>(keys).size() == 1, name + " " + keys);
                assertEquals(c.get("retry").asBoolean(), raised == null, name + " " + raised);
                if (raised != null) assertEquals(keys.get(0), raised.getIdempotencyKey(), name);
                if (c.has("wait_seconds")) {
                    assertTrue(waitedMs >= c.get("wait_seconds").asLong() * 1000 - 50, name + " waited " + waitedMs);
                }
            }
        }
    }
}
