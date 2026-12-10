package ai.forgebench;

import ai.forgebench.errors.ApiException;
import ai.forgebench.errors.ForgebenchStreamException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContractParityTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode contract(String name) throws IOException {
        return MAPPER.readTree(Files.readString(Path.of("../sdk-contract", name + ".json")));
    }

    private static HttpHeaders headers(Map<String, List<String>> values) {
        return HttpHeaders.of(values, (key, value) -> true);
    }

    @Test
    void classifiesStatusAndRetryPolicy() throws IOException {
        for (JsonNode c : contract("errors").get("status_cases")) {
            int status = c.get("status").asInt();
            ApiException error = Transport.errorFor(status, headers(Map.of()), new byte[0]);
            assertEquals(c.get("types").get(2).asText(), error.getClass().getSimpleName(), c.toString());
            assertEquals(status, error.getStatusCode());
            assertEquals(c.get("read_retry").asBoolean(), Transport.shouldRetryStatus("GET", false, status));
            assertEquals(c.get("write_retry").asBoolean(), Transport.shouldRetryStatus("POST", false, status));
            assertEquals(c.get("read_retry").asBoolean(), Transport.shouldRetryStatus("POST", true, status));
        }
    }

    @Test
    void parsesErrorEnvelopes() throws IOException {
        for (JsonNode c : contract("errors").get("body_cases")) {
            String id = c.get("id").asText();
            JsonNode body = c.get("body");
            String wire = body.isTextual() ? body.asText() : body.toString();
            ApiException error = Transport.errorFor(403, headers(Map.of("x-request-id", List.of("test-request"))),
                    wire.getBytes(StandardCharsets.UTF_8));
            assertEquals(c.get("code").asText(null), error.getCode(), id);
            assertEquals(c.get("message").asText(), error.getDetail(), id);
            assertEquals(body, MAPPER.valueToTree(error.getBody()), id);
            assertEquals("test-request", error.getRequestId(), id);
        }
    }

    @Test
    void parsesRetryAfter() throws IOException {
        for (JsonNode c : contract("errors").get("retry_after_cases")) {
            JsonNode header = c.get("header");
            long millis = Transport.retryAfter(headers(header.isNull() ? Map.of()
                    : Map.of("Retry-After", List.of(header.asText()))), 1).toMillis();
            JsonNode seconds = c.get("seconds");
            if (seconds.isNull()) {
                assertTrue(millis >= 500 && millis <= 1000, c.toString());
            } else {
                assertEquals(Math.round(seconds.asDouble() * 1000), millis, c.toString());
            }
        }
    }

    static Stream<JsonNode> streams() throws IOException {
        return StreamSupport.stream(contract("streaming").get("cases").spliterator(), false);
    }

    @ParameterizedTest
    @MethodSource("streams")
    void parsesStreamFrames(JsonNode c) throws IOException {
        String id = c.get("id").asText();
        try (MockServer server = new MockServer()) {
            server.on("/contract", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream body = exchange.getResponseBody()) {
                    for (JsonNode chunk : c.get("chunks")) {
                        body.write(chunk.asText().getBytes(StandardCharsets.UTF_8));
                        body.flush();
                    }
                }
            });
            Transport transport = new Transport("test-key", server.baseUrl(), Duration.ofSeconds(5),
                    Duration.ofSeconds(5), 0, Map.of(), null);
            try (SseStream stream = transport.streamSse("GET", "/contract", null, null, null,
                    c.get("require_terminal").asBoolean())) {
                ArrayNode events = MAPPER.createArrayNode();
                if (c.has("error")) {
                    ForgebenchStreamException error = assertThrows(ForgebenchStreamException.class,
                            () -> stream.forEachRemaining(events::add), id);
                    assertEquals(c.get("error").asText(), error.getCode(), id);
                    if (c.has("message")) {
                        assertEquals(c.get("message").asText(), error.getMessage(), id);
                    }
                } else {
                    stream.forEachRemaining(events::add);
                }
                assertEquals(c.has("line_reader_events") ? c.get("line_reader_events") : c.get("events"), events, id);
            }
        }
    }
}
