package ai.forgebench;

import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;

/**
 * An {@link HttpClient} that answers in memory, for https addresses a {@link MockServer} can't serve. The host
 * {@code plane.internal.test} says it is a data plane; no other does.
 */
final class FakeHttpClient extends HttpClient {
    static final class Reply {
        final int status;
        final String body;
        /** Thrown instead of answering: the request left, and no answer came. */
        IOException lost;

        Reply(int status, String body) {
            this.status = status;
            this.body = body;
        }

        static Reply lost(IOException error) {
            Reply reply = new Reply(0, "");
            reply.lost = error;
            return reply;
        }
    }

    final List<HttpRequest> requests = Collections.synchronizedList(new ArrayList<>());
    Function<HttpRequest, Reply> reply = r -> new Reply(200, "{}");
    Function<HttpRequest, Reply> health = r -> new Reply(200,
            "{\"own_data_plane\":" + r.uri().getHost().equals("plane.internal.test") + "}");

    List<String> calls() {
        synchronized (requests) {
            return requests.stream()
                    .map(r -> r.method() + " " + r.uri().getHost() + r.uri().getPath())
                    .collect(Collectors.toList());
        }
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException {
        requests.add(request);
        Reply r = (request.uri().getPath().equals("/health") ? health : reply).apply(request);
        if (r == null) throw new IOException("no route");
        if (r.lost != null) throw r.lost;
        HttpHeaders headers = HttpHeaders.of(Map.of(), (k, v) -> true);
        HttpResponse.BodySubscriber<T> subscriber = handler.apply(new HttpResponse.ResponseInfo() {
            @Override public int statusCode() { return r.status; }
            @Override public HttpHeaders headers() { return headers; }
            @Override public Version version() { return Version.HTTP_1_1; }
        });
        subscriber.onSubscribe(new Flow.Subscription() {
            @Override public void request(long n) {}
            @Override public void cancel() {}
        });
        subscriber.onNext(List.of(ByteBuffer.wrap(r.body.getBytes(StandardCharsets.UTF_8))));
        subscriber.onComplete();
        T body = subscriber.getBody().toCompletableFuture().join();
        return new HttpResponse<T>() {
            @Override public int statusCode() { return r.status; }
            @Override public HttpRequest request() { return request; }
            @Override public Optional<HttpResponse<T>> previousResponse() { return Optional.empty(); }
            @Override public HttpHeaders headers() { return headers; }
            @Override public T body() { return body; }
            @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
            @Override public URI uri() { return request.uri(); }
            @Override public Version version() { return Version.HTTP_1_1; }
        };
    }

    @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                                                                   HttpResponse.BodyHandler<T> handler) {
        throw new UnsupportedOperationException();
    }

    @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
            HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> push) {
        throw new UnsupportedOperationException();
    }

    @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
    @Override public Optional<Duration> connectTimeout() { return Optional.empty(); }
    @Override public Redirect followRedirects() { return Redirect.NEVER; }
    @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
    @Override public SSLContext sslContext() { throw new UnsupportedOperationException(); }
    @Override public SSLParameters sslParameters() { return new SSLParameters(); }
    @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
    @Override public Version version() { return Version.HTTP_1_1; }
    @Override public Optional<Executor> executor() { return Optional.empty(); }
}
