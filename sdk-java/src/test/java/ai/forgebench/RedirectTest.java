package ai.forgebench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ai.forgebench.errors.ApiException;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The default client never follows a redirect: it would re-send prompts and custom headers to another host. */
class RedirectTest {
    @ParameterizedTest
    @ValueSource(ints = {301, 302, 303, 307, 308})
    void aRedirectIsAnApiErrorAndNothingReachesTheOtherHost(int status) throws IOException {
        try (MockServer other = new MockServer(); MockServer plane = new MockServer()) {
            MockServer.Responder redirect = ex -> {
                ex.getResponseHeaders().set("Location", other.baseUrl() + "/stolen");
                ex.sendResponseHeaders(status, -1);
            };
            plane.on("/v1/chat/completions", redirect).on("/v1/auth/whoami", redirect);
            Forgebench client = Forgebench.builder().env(Map.of("FORGEBENCH_TRACING_ENABLED", "false")::get)
                    .apiKey("sk_test").baseUrl(plane.baseUrl()).maxRetries(0).build();
            ChatCompletionRequest chat =
                    ChatCompletionRequest.builder().model("m").addMessage(ChatMessage.user("hi")).build();

            for (Runnable call : List.<Runnable>of(
                    () -> client.chat().completions().create(chat),
                    () -> client.chat().completions().createStream(chat),
                    client::whoami)) {
                assertEquals(status, assertThrows(ApiException.class, call::run).getStatusCode());
            }
            assertEquals(List.of(), other.requests);
        }
    }
}
