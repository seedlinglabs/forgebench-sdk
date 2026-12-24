package ai.forgebench;

import ai.forgebench.errors.ApiException;
import ai.forgebench.errors.AuthenticationException;
import ai.forgebench.errors.BudgetExceededException;
import ai.forgebench.errors.TokenCapExceededException;
import ai.forgebench.errors.ConflictException;
import ai.forgebench.errors.ForgebenchConnectionException;
import ai.forgebench.errors.ForgebenchException;
import ai.forgebench.errors.NotFoundException;
import ai.forgebench.errors.PermissionDeniedException;
import ai.forgebench.errors.RateLimitException;
import ai.forgebench.errors.ServerException;
import ai.forgebench.errors.ValidationException;
import ai.forgebench.errors.WorkspaceOnDataPlaneException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;

/**
 * HTTP transport behind every resource.
 *
 * <p>Centralizes: base-URL handling, the {@code Authorization: Bearer sk_...}
 * header (the SDK is the permanent programmatic/api-key path), JSON
 * (de)serialization, typed error mapping, bounded retries on transient
 * failures, and Server-Sent Events parsing for streamed chat completions.
 *
 * <p>Retries: reads (GET/PUT/DELETE) retry on 408/425/429/500/502/503/504 and on
 * network errors and read timeouts (contract: packages/sdk-contract/retry.json). Writes (POST/PATCH) retry
 * ONLY when the server cannot have processed them: a 429, or a failure to
 * connect. Never on a 5xx or an error after the request was sent: a replay
 * would be a second effect (a second A2A task, a second tool report).
 * A write the caller marks idempotent (sending it twice has the same effect
 * as once — trace batches, stored by step id) retries like a read. So does a
 * POST to an {@link #IDEMPOTENCY_KEY_PATHS} route (chat): it carries one
 * {@code Idempotency-Key} per call, the same on each retry, and the control
 * plane claims the key before any budget hold or upstream call, so a retry
 * replays the stored response or answers 409 and is never billed twice.
 * Such a call also retries a 409 {@code idempotency_key_in_flight} (the first
 * call with its key is still running) after its {@code Retry-After}; a 409
 * completed or reused is final. The key is on the raised error
 * ({@link ForgebenchException#getIdempotencyKey()}). A client-wide default
 * {@code Idempotency-Key} header is dropped: every call would share it. A
 * stream follows its request's rule before it opens; once events flow
 * nothing retries.
 */
final class Transport {
    static final String DEFAULT_BASE_URL = "https://api.forgebench.ai";
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);
    static final int DEFAULT_MAX_RETRIES = 2;
    // The per-read timeout only bounds each individual wait for a line — a
    // connection that stays open but trickles data slower than that never
    // trips it. This is a SEPARATE, cumulative wall-clock deadline over the
    // WHOLE streamed call, so a stalled-but-alive stream still gets closed out.
    static final Duration DEFAULT_STREAM_TIMEOUT = Duration.ofSeconds(300);

    private static final Set<Integer> RETRY_STATUSES = Set.of(408, 425, 429, 500, 502, 503, 504);
    private static final Set<String> UNSAFE_METHODS = Set.of("POST", "PATCH");
    static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    static final Set<String> IDEMPOTENCY_KEY_PATHS = Set.of("/v1/chat/completions", "/v1/responses", "/v1/messages");
    /** The 409 code a keyed call waits out and retries: the first call with its key is still running. */
    static final String IDEMPOTENCY_KEY_IN_FLIGHT = "idempotency_key_in_flight";
    // A client-wide Idempotency-Key is dropped with one warning per process (see buildHeaders).
    static final java.util.concurrent.atomic.AtomicBoolean WARNED_DEFAULT_KEY = new java.util.concurrent.atomic.AtomicBoolean();
    // Headroom over a long poll's server-side wait for the round trip itself.
    private static final Duration LONG_POLL_SLACK = Duration.ofSeconds(15);

    private final Addresses addresses;
    private final Duration timeout;
    private final Duration streamTimeout;
    private final int maxRetries;
    private final Map<String, String> headers;
    private final HttpClient client;

    /** A transport with one address. */
    Transport(String apiKey, String baseUrl, Duration timeout, Duration streamTimeout, int maxRetries,
              Map<String, String> defaultHeaders, HttpClient httpClient) {
        this(apiKey, baseUrl, null, timeout, streamTimeout, maxRetries, defaultHeaders, httpClient);
    }

    Transport(String apiKey, String baseUrl, String controlUrl, Duration timeout, Duration streamTimeout,
              int maxRetries, Map<String, String> defaultHeaders, HttpClient httpClient) {
        this.timeout = timeout;
        this.streamTimeout = streamTimeout;
        this.maxRetries = Math.max(0, maxRetries);
        this.headers = buildHeaders(apiKey, defaultHeaders);
        this.client = httpClient != null ? httpClient : newClient(timeout);
        this.addresses = new Addresses(baseUrl, controlUrl, client, headers);
    }

    private static HttpClient newClient(Duration timeout) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(timeout)
                // HTTP/1.1 like the Python SDK: no h2c upgrade dance against a
                // plaintext local stack.
                .version(HttpClient.Version.HTTP_1_1);
        SSLContext trust = Trust.context(System.getenv(Trust.CA_BUNDLE_ENV));
        if (trust != null) builder.sslContext(trust);
        return builder.build();
    }

    String baseUrl() {
        return addresses.baseUrl();
    }

    private static Map<String, String> buildHeaders(String apiKey, Map<String, String> extra) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Accept", "application/json");
        h.put("User-Agent", "forgebench-sdk-java/" + Version.VERSION);
        if (apiKey != null && !apiKey.isEmpty()) h.put("Authorization", "Bearer " + apiKey);
        if (extra != null) {
            extra.forEach((k, v) -> {
                if (!k.equalsIgnoreCase(IDEMPOTENCY_KEY_HEADER)) {
                    h.put(k, v);
                } else if (WARNED_DEFAULT_KEY.compareAndSet(false, true)) {
                    // One key shared by every call would make the second call a replay or a 409.
                    System.getLogger("forgebench").log(System.Logger.Level.WARNING,
                            "forgebench: ignoring the Idempotency-Key default header; every call would share it. "
                                    + "Each chat call mints its own key; set one per call with "
                                    + "ChatCompletionRequest.Builder.idempotencyKey to choose it.");
                }
            });
        }
        return h;
    }

    // --- JSON request/response ------------------------------------------------

    /** Sends a JSON request and returns the parsed body, or null on 204/empty. */
    JsonNode request(String method, String path, Object jsonBody, Map<String, ?> params,
                     Map<String, String> extraHeaders) {
        return request(method, path, jsonBody, params, extraHeaders, null);
    }

    /**
     * As {@link #request(String, String, Object, Map, Map)}, for a long poll:
     * the server holds the response up to {@code longPoll}, so the wait for
     * response headers is stretched to cover it.
     */
    JsonNode request(String method, String path, Object jsonBody, Map<String, ?> params,
                     Map<String, String> extraHeaders, Duration longPoll) {
        return request(method, path, jsonBody, params, extraHeaders, longPoll, false);
    }

    /**
     * A write whose replay is harmless ({@code idempotent}): retried like a
     * read, on 5xx and network errors too. Only for requests that have the
     * same effect however often they are sent.
     */
    JsonNode requestIdempotent(String method, String path, Object jsonBody) {
        return request(method, path, jsonBody, null, null, null, true);
    }

    private JsonNode request(String method, String path, Object jsonBody, Map<String, ?> params,
                             Map<String, String> extraHeaders, Duration longPoll, boolean idempotent) {
        boolean keyed = mintsIdempotencyKey(method, path);
        Map<String, String> sent = withIdempotencyKey(keyed, extraHeaders);
        String key = keyed ? headerValue(sent, IDEMPOTENCY_KEY_HEADER) : null;
        HttpRequest req = buildRequest(method, path, jsonBody, params, sent, false, longPoll, null, null, false);
        HttpResponse<byte[]> resp;
        try {
            resp = send(req, HttpResponse.BodyHandlers.ofByteArray(), idempotent || keyed, key);
            if (resp.statusCode() / 100 != 2 && addresses.readsFromControl(method, path, req.uri(),
                    errorFor(resp.statusCode(), resp.headers(), resp.body()))) {
                resp = heldByControl(
                        buildRequest(method, path, null, params, sent, false, longPoll, null, null, true), resp);
            }
            raiseForResponse(resp.statusCode(), resp.headers(), resp.body());
        } catch (ForgebenchException e) {
            if (key != null) e.setIdempotencyKey(key);
            throw e;
        }
        byte[] body = resp.body();
        if (resp.statusCode() == 204 || body == null || body.length == 0) return null;
        try {
            return Json.READER.readTree(body);
        } catch (IOException e) {
            throw new ForgebenchException("control plane returned a non-JSON body: " + e.getMessage(), e);
        }
    }

    /** The control plane's copy of a run or task, or {@code planeAnswer} when it has none to give. */
    private HttpResponse<byte[]> heldByControl(HttpRequest read, HttpResponse<byte[]> planeAnswer) {
        try {
            HttpResponse<byte[]> resp = send(read, HttpResponse.BodyHandlers.ofByteArray(), false, null);
            return resp.statusCode() / 100 == 2 ? resp : planeAnswer;
        } catch (ForgebenchException e) {
            return planeAnswer;
        }
    }

    <T> T convert(JsonNode node, Class<T> type) {
        try {
            return Json.READER.treeToValue(node, type);
        } catch (JsonProcessingException e) {
            throw new ForgebenchException("could not parse " + type.getSimpleName() + ": " + e.getMessage(), e);
        }
    }

    /**
     * Sends a request and returns the raw response (status already checked).
     * Body is {@code jsonBody} as JSON, or {@code rawBody} with
     * {@code rawContentType} (multipart); callers read bytes + headers.
     */
    HttpResponse<byte[]> requestRaw(String method, String path, Object jsonBody, byte[] rawBody,
                                    String rawContentType, Map<String, String> extraHeaders) {
        HttpRequest req = buildRequest(method, path, jsonBody, null, extraHeaders, false, null, rawBody, rawContentType,
                false);
        HttpResponse<byte[]> resp = send(req, HttpResponse.BodyHandlers.ofByteArray(), false, null);
        raiseForResponse(resp.statusCode(), resp.headers(), resp.body());
        return resp;
    }

    /** A JSON object as a plain map (null for an empty body). */
    static Map<String, Object> toMap(JsonNode node) {
        return node == null || node.isNull() ? null
                : Json.READER.convertValue(node, new TypeReference<Map<String, Object>>() {});
    }

    /** A JSON array, or an object wrapping one under {@code data}, as plain maps. */
    static List<Map<String, Object>> toList(JsonNode node) {
        JsonNode items = node == null ? null : node.isArray() ? node : node.get("data");
        return items == null || items.isNull() ? new java.util.ArrayList<>()
                : Json.READER.convertValue(items, new TypeReference<List<Map<String, Object>>>() {});
    }

    /** A path segment, percent-encoded; rejects ids that would change the route ({@code ""}, {@code .}, {@code ..}). */
    static String seg(String s) {
        if (s == null || s.isEmpty() || s.equals(".") || s.equals("..")) {
            throw new IllegalArgumentException("id must be a non-empty path segment (not '.' or '..')");
        }
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    // --- Server-Sent Events -----------------------------------------------------

    /**
     * Opens a streamed request. Non-2xx responses raise the typed error before
     * any event is read; a 429 or a failure to connect retries like any other
     * write, nothing else does.
     */
    SseStream streamSse(String method, String path, Object jsonBody, Map<String, ?> params,
                        Map<String, String> extraHeaders) {
        return streamSse(method, path, jsonBody, params, extraHeaders, false);
    }

    /**
     * With {@code requireTerminal} (agent runs), a stream that ends without a
     * terminal frame raises {@code stream_truncated}.
     */
    SseStream streamSse(String method, String path, Object jsonBody, Map<String, ?> params,
                        Map<String, String> extraHeaders, boolean requireTerminal) {
        boolean keyed = mintsIdempotencyKey(method, path);
        Map<String, String> sent = withIdempotencyKey(keyed, extraHeaders);
        String key = keyed ? headerValue(sent, IDEMPOTENCY_KEY_HEADER) : null;
        HttpRequest req = buildRequest(method, path, jsonBody, params, sent, true, null, null, null, false);
        HttpResponse<StreamBody> resp;
        StreamBody body;
        try {
            resp = send(req, Transport::streamBodyHandler, keyed, key);
            body = resp.body();
            if (body.errorBytes != null) {
                raiseForResponse(resp.statusCode(), resp.headers(), body.errorBytes);
            }
        } catch (ForgebenchException e) {
            if (key != null) e.setIdempotencyKey(key);
            throw e;
        }
        return new SseStream(body.lines, resp.headers(), timeout, streamTimeout, requireTerminal);
    }

    /** Whether a request gets an {@code Idempotency-Key} (and so retries as idempotent). */
    static boolean mintsIdempotencyKey(String method, String path) {
        String route = "/" + path.replaceAll("^/+", "").split("\\?", 2)[0];
        return "POST".equalsIgnoreCase(method) && IDEMPOTENCY_KEY_PATHS.contains(route);
    }

    /**
     * {@code extraHeaders} plus a fresh uuid4 key, unless the caller already set
     * one for this call (in any case; a client-wide default never counts). The
     * request is built once and resent as is, so every retry carries the same key.
     */
    private static Map<String, String> withIdempotencyKey(boolean keyed, Map<String, String> extraHeaders) {
        if (!keyed || hasHeader(extraHeaders, IDEMPOTENCY_KEY_HEADER)) {
            return extraHeaders;
        }
        Map<String, String> out = extraHeaders == null ? new LinkedHashMap<>() : new LinkedHashMap<>(extraHeaders);
        out.put(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString());
        return out;
    }

    private static boolean hasHeader(Map<String, String> h, String name) {
        return headerValue(h, name) != null;
    }

    private static String headerValue(Map<String, String> h, String name) {
        if (h == null) return null;
        for (Map.Entry<String, String> e : h.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name) && e.getValue() != null) return e.getValue();
        }
        return null;
    }

    /** Either a live line queue (2xx) or the buffered error body (anything else). */
    static final class StreamBody {
        final LineQueue lines;
        final byte[] errorBytes;

        private StreamBody(LineQueue lines, byte[] errorBytes) {
            this.lines = lines;
            this.errorBytes = errorBytes;
        }
    }

    private static HttpResponse.BodySubscriber<StreamBody> streamBodyHandler(HttpResponse.ResponseInfo info) {
        if (info.statusCode() / 100 != 2) {
            return HttpResponse.BodySubscribers.mapping(
                    HttpResponse.BodySubscribers.ofByteArray(), b -> new StreamBody(null, b));
        }
        LineQueue lines = new LineQueue();
        HttpResponse.BodySubscriber<Void> inner = HttpResponse.BodySubscribers.fromLineSubscriber(lines);
        StreamBody body = new StreamBody(lines, null);
        // Hand the response back as soon as headers arrive — the lines are
        // consumed from the queue while the body is still streaming.
        return new HttpResponse.BodySubscriber<StreamBody>() {
            @Override public CompletionStage<StreamBody> getBody() { return CompletableFuture.completedFuture(body); }
            @Override public void onSubscribe(Flow.Subscription s) { inner.onSubscribe(s); }
            @Override public void onNext(List<ByteBuffer> item) { inner.onNext(item); }
            @Override public void onError(Throwable t) { inner.onError(t); }
            @Override public void onComplete() { inner.onComplete(); }
        };
    }

    /** Receives body lines on the HTTP client's thread; the caller polls them. */
    static final class LineQueue implements Flow.Subscriber<String> {
        static final Object END = new Object();

        private final BlockingQueue<Object> queue = new LinkedBlockingQueue<>();
        private volatile Flow.Subscription subscription;
        private volatile boolean cancelled;

        @Override public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            if (cancelled) s.cancel();
            else s.request(Long.MAX_VALUE);
        }
        @Override public void onNext(String line) { queue.add(line); }
        @Override public void onError(Throwable t) { queue.add(t); }
        @Override public void onComplete() { queue.add(END); }

        /** The next line, {@link #END}, a {@link Throwable}, or null on timeout. */
        Object poll(long millis) throws InterruptedException {
            return queue.poll(millis, TimeUnit.MILLISECONDS);
        }

        /** Stops delivery and wakes a reader blocked in {@link #poll} (as end of body). */
        void cancel() {
            cancelled = true;
            Flow.Subscription s = subscription;
            if (s != null) s.cancel();
            queue.add(END);
        }
    }

    // --- plumbing -----------------------------------------------------------------

    private HttpRequest buildRequest(String method, String path, Object jsonBody, Map<String, ?> params,
                                     Map<String, String> extraHeaders, boolean stream, Duration longPoll,
                                     byte[] rawBody, String rawContentType, boolean fromControl) {
        Duration t = longPoll == null ? timeout : max(timeout, longPoll.plus(LONG_POLL_SLACK));
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(fullUrl(path, params, fromControl)))
                // For a stream this bounds only the wait for response headers.
                .timeout(t);
        headers.forEach(b::setHeader);
        if (stream) b.setHeader("Accept", "text/event-stream");
        // Unset values are dropped, so a caller can pass {X-Parent-Call: parent}
        // unconditionally and an absent parent simply sends no header (the
        // server treats a missing header as "this call is a root").
        if (extraHeaders != null) {
            extraHeaders.forEach((k, v) -> { if (v != null) b.setHeader(k, v); });
        }
        if (rawBody != null) {
            b.setHeader("Content-Type", rawContentType);
            b.method(method, HttpRequest.BodyPublishers.ofByteArray(rawBody));
        } else if (jsonBody != null) {
            try {
                b.setHeader("Content-Type", "application/json");
                b.method(method, HttpRequest.BodyPublishers.ofByteArray(Json.WRITER.writeValueAsBytes(jsonBody)));
            } catch (JsonProcessingException e) {
                throw new ForgebenchException("could not serialize request body: " + e.getMessage(), e);
            }
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return b.build();
    }

    private String fullUrl(String path, Map<String, ?> params, boolean fromControl) {
        StringBuilder url = new StringBuilder(addresses.resolve(path, fromControl));
        if (params != null) {
            char sep = '?';
            for (Map.Entry<String, ?> e : params.entrySet()) {
                if (e.getValue() == null) continue;
                url.append(sep)
                        .append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                        .append(URLEncoder.encode(String.valueOf(e.getValue()), StandardCharsets.UTF_8));
                sep = '&';
            }
        }
        return url.toString();
    }

    /**
     * Sends with bounded retries, like the Py/TS SDKs: reads (GET/PUT/DELETE) and
     * idempotent writes (trace batches, keyed chat calls) retry on 408/425/429/5xx and
     * transport errors; other writes (POST/PATCH) retry only where the server cannot
     * have processed the request, a 429 or a failure to connect. Never on a 5xx or a
     * connection dropped mid-request: a replay would be a second effect.
     */
    private <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> handler, boolean idempotent,
                                     String idempotencyKey) {
        for (int attempt = 0; ; attempt++) {
            HttpResponse<T> resp;
            try {
                resp = client.send(req, handler);
            } catch (IOException e) {
                if (attempt < maxRetries && shouldRetryError(req.method(), idempotent, e)) {
                    sleep(backoff(attempt));
                    continue;
                }
                throw new ForgebenchConnectionException(
                        "failed to reach control plane at " + req.uri() + ": " + e, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ForgebenchConnectionException("interrupted calling " + req.uri(), e);
            }
            if (attempt < maxRetries && shouldRetryStatus(req.method(), idempotent, resp.statusCode())) {
                discard(resp);
                sleep(retryAfter(resp.headers(), attempt));
                continue;
            }
            if (attempt < maxRetries && idempotencyKey != null && resp.statusCode() == 409
                    && shouldRetryConflict(errorFor(409, resp.headers(), errorBytes(resp)).getCode())) {
                // The first call with this key is still running: wait it out, then ask again with the same key.
                discard(resp);
                sleep(retryAfter(resp.headers(), attempt));
                continue;
            }
            return resp;
        }
    }

    /** Whether a 409 with server code {@code code} may be retried (contract: retry.json idempotency_key.retry_cases). */
    static boolean shouldRetryConflict(String code) {
        return IDEMPOTENCY_KEY_IN_FLIGHT.equals(code);
    }

    private static byte[] errorBytes(HttpResponse<?> resp) {
        Object body = resp.body();
        if (body instanceof byte[]) return (byte[]) body;
        if (body instanceof StreamBody) return ((StreamBody) body).errorBytes;
        return null;
    }

    /** Whether a response with {@code status} may be retried (see the class comment). */
    static boolean shouldRetryStatus(String method, boolean idempotent, int status) {
        return UNSAFE_METHODS.contains(method) && !idempotent ? status == 429 : RETRY_STATUSES.contains(status);
    }

    /** Whether a failed attempt may be retried (see the class comment). */
    static boolean shouldRetryError(String method, boolean idempotent, IOException error) {
        return idempotent || !UNSAFE_METHODS.contains(method) || isConnectFailure(error);
    }

    /**
     * True when {@code error} (or a cause up the chain) happened while
     * CONNECTING — before a single request byte reached the server: refused,
     * unknown host (a {@code ConnectException} caused by
     * {@code UnresolvedAddressException} in java.net.http), connect timeout, no
     * route, or a failed TLS handshake. A plain {@code SSLException} is not
     * counted: it can also come after the request was sent.
     */
    static boolean isConnectFailure(Throwable error) {
        int depth = 0;
        for (Throwable t = error; t != null && depth < 8; t = t.getCause(), depth++) {
            if (t instanceof ConnectException || t instanceof HttpConnectTimeoutException
                    || t instanceof NoRouteToHostException || t instanceof UnresolvedAddressException
                    || t instanceof SSLHandshakeException) {
                return true;
            }
        }
        return false;
    }

    private static void discard(HttpResponse<?> resp) {
        Object body = resp.body();
        if (body instanceof StreamBody && ((StreamBody) body).lines != null) {
            ((StreamBody) body).lines.cancel();
        }
    }

    private static Duration max(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    /** A wait as the control plane reads it: seconds, as a decimal. */
    static String seconds(Duration d) {
        return BigDecimal.valueOf(d.toMillis()).movePointLeft(3).stripTrailingZeros().toPlainString();
    }

    /** Exponential backoff, 0.5s doubling to 8s, with equal jitter (half to full). */
    static Duration backoff(int attempt) {
        double base = Math.min(500 * Math.pow(2, attempt), 8000);
        return Duration.ofMillis((long) (base / 2 + ThreadLocalRandom.current().nextDouble() * base / 2));
    }

    /** {@code Retry-After} in seconds (capped at 30), else the backoff; an HTTP-date or a negative value is not honoured. */
    static Duration retryAfter(HttpHeaders headers, int attempt) {
        String ra = headers.firstValue("retry-after").orElse("").trim();
        // Plain non-negative decimal seconds only (retry.json): not "0x10", "5d", "1e1".
        if (ra.matches("[0-9]+(\\.[0-9]+)?")) {
            return Duration.ofMillis((long) (Math.min(Double.parseDouble(ra), 30.0) * 1000));
        }
        return backoff(attempt);
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ForgebenchConnectionException("interrupted while backing off", e);
        }
    }

    /**
     * Raise the most specific {@link ApiException} for a non-2xx response.
     * 2xx responses return without raising.
     */
    static void raiseForResponse(int status, HttpHeaders headers, byte[] raw) {
        if (status / 100 == 2) return;
        throw errorFor(status, headers, raw);
    }

    /** The most specific {@link ApiException} for a non-2xx response, not thrown. */
    static ApiException errorFor(int status, HttpHeaders headers, byte[] raw) {

        String code = null;
        String detail = null;
        Object body = null;
        String text = raw == null ? "" : new String(raw, StandardCharsets.UTF_8);
        try {
            JsonNode node = Json.READER.readTree(text);
            body = node == null ? null : Json.READER.convertValue(node, Object.class);
            if (node != null && node.isObject()) {
                // Two response shapes reach this code:
                //   generic ErrorResponse:  {"detail": str, "code": str | null}
                //   structured error body:  {"detail": {"message": ..., "code": ...}}
                // FastAPI nests a dict detail under "detail", so code is read
                // from wherever the raiser actually put it.
                JsonNode d = node.get("detail");
                if ((d == null || d.isNull()) && node.hasNonNull("error")) {
                    // OpenAI-style envelope on the audio routes:
                    // {"error": {"code", "message"}} or {"error": "model_not_allowed"}.
                    JsonNode e = node.get("error");
                    if (e.isTextual()) {
                        d = Json.READER.createObjectNode().put("code", e.asText()).put("message", e.asText());
                    } else {
                        d = e;
                    }
                }
                JsonNode c;
                if (d != null && d.isObject()) {
                    JsonNode m = d.get("message");
                    detail = m != null && !m.isNull() ? m.asText() : d.toString();
                    c = d.get("code");
                    // model_not_allowed et al. arrive as `code` or `error`.
                    if ((c == null || c.isNull()) && d.hasNonNull("error") && d.get("error").isTextual()) {
                        c = d.get("error");
                    }
                } else {
                    detail = d == null || d.isNull() ? null : (d.isTextual() ? d.asText() : d.toString());
                    c = node.get("code");
                }
                code = c == null || c.isNull() ? null : c.asText();
            }
        } catch (IOException e) {
            body = text.isEmpty() ? null : text;
            detail = text.isEmpty() ? null : text;
        }

        String message = detail != null ? detail : "HTTP " + status;
        String requestId = headers.firstValue("x-request-id").orElse(null);

        switch (status) {
            case 401: return new AuthenticationException(message, status, code, body, requestId);
            case 402:
                if ("token_cap_exceeded".equals(code)) {
                    return new TokenCapExceededException(message, status, code, body, requestId);
                }
                return new BudgetExceededException(message, status, code, body, requestId);
            case 403:
                if ("workspace_on_data_plane".equals(code)) {
                    return new WorkspaceOnDataPlaneException(message, status, code, body, requestId);
                }
                return new PermissionDeniedException(message, status, code, body, requestId);
            case 404: return new NotFoundException(message, status, code, body, requestId);
            case 409: return new ConflictException(message, status, code, body, requestId);
            case 422: return new ValidationException(message, status, code, body, requestId);
            case 429: return new RateLimitException(message, status, code, body, requestId);
            default:
                if (status >= 500) return new ServerException(message, status, code, body, requestId);
                return new ApiException(message, status, code, body, requestId);
        }
    }
}
