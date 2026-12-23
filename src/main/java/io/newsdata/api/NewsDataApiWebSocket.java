package io.newsdata.api;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import com.fasterxml.jackson.databind.JsonNode;

import io.newsdata.api.exception.NewsdataValidationException;
import io.newsdata.api.exception.NewsdataWebSocketAuthException;
import io.newsdata.api.exception.NewsdataWebSocketException;

/**
 * NewsData.io real-time WebSocket service.
 *
 * <p>The real-time service is part of API v2, so registrations take the v2
 * filter names and responses carry the v2 envelope and article layout.
 *
 * <p>Registers, lists, and deletes the account's real-time queries and streams
 * the responses for a registered query. A query matches news
 * ({@link #websocketRegisterNews}) or financial-market news
 * ({@link #websocketRegisterMarket}, which needs market access on the plan).
 * The management calls go through the wrapped {@link NewsDataApiClient}:
 *
 * <pre>{@code
 * NewsDataApiClient client = NewsDataApiClient.builder().apiKey(apiKey).build();
 * try (NewsDataApiWebSocket ws = new NewsDataApiWebSocket(client)) {
 *     NewsdataResponse registered = ws.websocketRegisterNews(Params.of().with("q", "bitcoin"));
 *     String id = registered.results().path("registration_id").asText();
 *
 *     // Streamed articles use the v2 layout.
 *     ws.stream(id, response -> {
 *         for (ArticleV2 a : response.articlesV2(client.objectMapper())) {
 *             String source = a.source() != null ? a.source().name() : "unknown source";
 *             System.out.println(a.title() + " - " + a.url() + " (" + source + ")");
 *         }
 *         return true;   // keep streaming; return false to stop
 *     });
 * }
 * }</pre>
 *
 * <p>Transient drops (network errors, server restarts, abnormal closes) are
 * reconnected automatically with a capped exponential backoff; build with
 * {@code reconnect(false)} to stop on the first disconnect. A permanent
 * rejection always throws {@link NewsdataWebSocketAuthException} and is never
 * retried. The error response the server sends with a refusal never reaches
 * the handler: it becomes the exception's message, {@code errorCode()} and
 * {@code responseBody()}.
 *
 * <p>A quiet stream is not a failure: when nothing arrives for
 * {@code pingInterval} the client sends a ping, and only when nothing comes
 * back within {@code pingTimeout} is the connection treated as dead and
 * reconnected.
 *
 * <p>Closing the instance (or leaving the try-with-resources block) stops an
 * in-flight {@link #stream} at once, from any thread.
 *
 * <p>A single {@code stream} call must not be shared between threads.
 */
public final class NewsDataApiWebSocket implements AutoCloseable {

    /** Sentinel queued when the connection closes normally. */
    private static final String NORMAL_CLOSE = new String("__normal_close__");

    /** Sentinel queued when the server answers a ping. */
    private static final Object PONG = new Object();

    /** Sentinel queued by {@link #close()} to wake a waiting stream. */
    private static final Object STOP = new Object();

    private final NewsDataApiClient client;
    private final String baseUrl;
    private final boolean reconnect;
    private final Duration reconnectDelay;
    private final Duration reconnectDelayMax;
    private final Duration handshakeTimeout;
    private final Duration pingInterval;
    private final Duration pingTimeout;
    private final Map<String, String> headers;

    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile WebSocket active;
    /** The queue the in-flight stream reads; {@link #close()} wakes it. */
    private volatile LinkedBlockingQueue<Object> activeQueue;

    /** Construct with the defaults; equivalent to {@code builder(client).build()}. */
    public NewsDataApiWebSocket(NewsDataApiClient client) {
        this(builder(client));
    }

    private NewsDataApiWebSocket(Builder b) {
        if (b.client == null) {
            throw new NewsdataValidationException("client is required", "client");
        }
        this.client = b.client;
        this.baseUrl = b.baseUrl;
        this.reconnect = b.reconnect;
        this.reconnectDelay = b.reconnectDelay;
        this.reconnectDelayMax = b.reconnectDelayMax;
        this.handshakeTimeout = b.handshakeTimeout;
        this.pingInterval = b.pingInterval;
        this.pingTimeout = b.pingTimeout;
        this.headers = Map.copyOf(b.headers);
    }

    /** A builder for the connection options. */
    public static Builder builder(NewsDataApiClient client) {
        return new Builder(client);
    }

    /** Fluent options for {@link NewsDataApiWebSocket}. */
    public static final class Builder {
        private final NewsDataApiClient client;
        private String baseUrl = Constants.WS_BASE_URL;
        private boolean reconnect = true;
        private Duration reconnectDelay = Constants.WS_RECONNECT_DELAY;
        private Duration reconnectDelayMax = Constants.WS_RECONNECT_DELAY_MAX;
        private Duration handshakeTimeout = Constants.WS_HANDSHAKE_TIMEOUT;
        private Duration pingInterval = Constants.WS_PING_INTERVAL;
        private Duration pingTimeout = Constants.WS_PING_TIMEOUT;
        private Map<String, String> headers = Map.of();

        private Builder(NewsDataApiClient client) {
            this.client = client;
        }

        /** WebSocket endpoint; override for staging / self-hosted / proxied. */
        public Builder baseUrl(String v) { this.baseUrl = v; return this; }

        /** Reconnect on transient drops. Default {@code true}. */
        public Builder reconnect(boolean v) { this.reconnect = v; return this; }

        /** Wait before the first reconnect; doubles after each failure. */
        public Builder reconnectDelay(Duration v) { this.reconnectDelay = v; return this; }

        /** Upper bound on the reconnect delay. */
        public Builder reconnectDelayMax(Duration v) { this.reconnectDelayMax = v; return this; }

        /** Bound on the opening handshake. */
        public Builder handshakeTimeout(Duration v) { this.handshakeTimeout = v; return this; }

        /**
         * Keepalive: after this long without a message the client sends a
         * ping. Default 20 seconds; {@link Duration#ZERO} turns keepalive off.
         */
        public Builder pingInterval(Duration v) { this.pingInterval = v; return this; }

        /**
         * Keepalive: how long to wait for anything after a ping before the
         * connection counts as dead and is reconnected. Default 20 seconds.
         */
        public Builder pingTimeout(Duration v) { this.pingTimeout = v; return this; }

        /** Extra HTTP headers for the opening handshake. */
        public Builder headers(Map<String, String> v) { this.headers = v; return this; }

        public NewsDataApiWebSocket build() { return new NewsDataApiWebSocket(this); }
    }

    // ---- query management -------------------------------------------------

    /**
     * Register a real-time news query.
     * See {@link NewsDataApiClient#websocketRegisterNews}.
     *
     * @param params query filters (may be a single {@code rawQuery})
     * @return the decoded response
     */
    public NewsdataResponse websocketRegisterNews(Map<String, Object> params) {
        return client.websocketRegisterNews(params);
    }

    /**
     * Register a real-time financial-market query; needs market access on the
     * plan. See {@link NewsDataApiClient#websocketRegisterMarket}.
     *
     * @param params query filters (may be a single {@code rawQuery})
     * @return the decoded response
     */
    public NewsdataResponse websocketRegisterMarket(Map<String, Object> params) {
        return client.websocketRegisterMarket(params);
    }

    /**
     * Register a real-time news query. Takes exactly the parameters of
     * {@link #websocketRegisterNews(Map)} and registers the same news query.
     *
     * @param params query filters (may be a single {@code rawQuery})
     * @return the decoded response
     * @deprecated Use {@link #websocketRegisterNews(Map)} instead, or
     *             {@link #websocketRegisterMarket(Map)} for market news.
     *             {@code websocketRegister} will be removed in a future
     *             release.
     */
    @Deprecated(forRemoval = true)
    public NewsdataResponse websocketRegister(Map<String, Object> params) {
        return client.websocketRegisterNews(params);
    }

    /** List registered queries. See {@link NewsDataApiClient#websocketFetch}. */
    public NewsdataResponse websocketFetch() {
        return client.websocketFetch();
    }

    /** Delete a registered query. See {@link NewsDataApiClient#websocketDelete}. */
    public NewsdataResponse websocketDelete(String registrationId) {
        return client.websocketDelete(registrationId);
    }

    // ---- streaming --------------------------------------------------------

    private String url(String registrationId) {
        return baseUrl
                + "?apikey=" + URLEncoder.encode(client.apiKey(), StandardCharsets.UTF_8)
                + "&registration_id=" + URLEncoder.encode(registrationId, StandardCharsets.UTF_8);
    }

    private Duration nextDelay(Duration delay) {
        Duration doubled = delay.multipliedBy(2);
        return doubled.compareTo(reconnectDelayMax) > 0 ? reconnectDelayMax : doubled;
    }

    /**
     * Connect and hand each response to {@code handler} as it arrives.
     * Responses carry {@code status}, {@code total_results} and
     * {@code results}, and their articles use the v2 layout: that of
     * {@link NewsDataApiClient#newsV2}, or of
     * {@link NewsDataApiClient#marketV2} for a market registration (with
     * {@link ArticleV2#marketId()} and {@link ArticleV2#ticker()}, no
     * {@code category} or {@code ai.region}).
     *
     * <p>Blocks until the handler returns {@code false}, the instance is
     * closed, the calling thread is interrupted, or — with reconnect
     * disabled — the connection drops.
     *
     * @param registrationId the registered query to stream
     * @param handler        returns {@code true} to keep streaming,
     *                       {@code false} to stop
     */
    public void stream(String registrationId, Predicate<NewsdataResponse> handler) {
        if (registrationId == null || registrationId.isEmpty()) {
            throw new NewsdataValidationException(
                    "registrationId must be a non-empty string", "registration_id");
        }
        if (handler == null) {
            throw new NewsdataValidationException("handler must not be null", "handler");
        }

        String url = url(registrationId);
        String logUrl = NewsDataApiClient.redactApiKey(url);
        Duration delay = reconnectDelay;
        closed.set(false);

        try {
            while (!closed.get()) {
                Outcome outcome;
                try {
                    outcome = runOnce(url, logUrl, handler);
                } catch (StopStream stop) {
                    return;
                }
                if (closed.get()) return;
                if (!reconnect) return;
                // A connection the server did not refuse resets the delay; a
                // refused one keeps backing off.
                if (outcome == Outcome.ACCEPTED) delay = reconnectDelay;

                // Transient failure, or a normal close with reconnect enabled:
                // wait (capped exponential backoff) and reconnect.
                client.logFromWebSocket("warn",
                        "reconnecting to " + logUrl + " in " + delay.toMillis() + "ms");
                if (!pause(delay)) return;
                delay = nextDelay(delay);
            }
        } finally {
            closeActive();
        }
    }

    /** How one connection ended, for the reconnect delay. */
    private enum Outcome {
        /** The handshake failed. */
        NOT_OPENED,
        /** The connection opened and the server did not refuse it. */
        ACCEPTED,
        /** The connection opened, then the server sent an error response. */
        REFUSED
    }

    /**
     * Sleep before a reconnect; {@link #close()} or an interrupt ends the wait
     * early.
     *
     * @return {@code false} when the stream should stop instead
     */
    private boolean pause(Duration delay) {
        LinkedBlockingQueue<Object> wake = new LinkedBlockingQueue<>();
        activeQueue = wake;
        if (closed.get()) return false;
        try {
            return wake.poll(delay.toMillis(), TimeUnit.MILLISECONDS) == null && !closed.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Hold a single connection open until it drops or the handler stops it.
     *
     * @return how the connection ended
     * @throws StopStream when the handler or {@link #close()} stopped the stream
     */
    private Outcome runOnce(String url, String logUrl, Predicate<NewsdataResponse> handler) {
        LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
        activeQueue = queue;
        if (closed.get()) throw new StopStream();

        WebSocket socket;
        try {
            socket = openSocket(url, queue);
        } catch (StopStream stop) {
            throw stop;
        } catch (Exception e) {
            if (closed.get()) throw new StopStream();
            handleFailure(unwrap(e), logUrl, null);
            return Outcome.NOT_OPENED;
        }

        active = socket;
        if (closed.get()) { // close() raced the end of the handshake
            socket.abort();
            throw new StopStream();
        }
        client.logFromWebSocket("info", "connected to " + logUrl);
        socket.request(1);

        boolean keepalive = isPositive(pingInterval);
        boolean awaitingPong = false;
        // The error response the server sends right before it closes a refused
        // connection. Never handed to the handler: raised with that close.
        Refusal refusal = null;

        while (true) {
            Object item;
            try {
                if (!keepalive) {
                    item = queue.take();
                } else {
                    Duration wait = awaitingPong && isPositive(pingTimeout) ? pingTimeout : pingInterval;
                    item = queue.poll(wait.toMillis(), TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new StopStream();
            }
            if (closed.get() || item == STOP) throw new StopStream();

            if (item == null) {
                // Nothing arrived for a while. That is not a failure; check the
                // connection is alive with a ping.
                if (awaitingPong) {
                    socket.abort();
                    handleFailure(new KeepaliveTimeout(), logUrl, refusal);
                    return refusal != null ? Outcome.REFUSED : Outcome.ACCEPTED;
                }
                socket.sendPing(ByteBuffer.allocate(0));
                awaitingPong = true;
                continue;
            }
            // Anything at all (a pong included) shows the connection is alive.
            awaitingPong = false;

            if (item == PONG) continue;
            if (item == NORMAL_CLOSE) {
                return refusal != null ? Outcome.REFUSED : Outcome.ACCEPTED;
            }
            if (item instanceof Throwable) {
                handleFailure((Throwable) item, logUrl, refusal);
                return refusal != null ? Outcome.REFUSED : Outcome.ACCEPTED;
            }

            String text = (String) item;
            JsonNode node = parse(text);
            if (node == null) continue; // skip malformed frames
            if ("error".equals(node.path("status").asText(null))) {
                refusal = new Refusal(text, node);
                continue;
            }
            if (!handler.test(toResponse(node))) {
                throw new StopStream();
            }
        }
    }

    /**
     * Open one connection, waiting at most the handshake timeout. The wait
     * checks {@link #close()} often, so a close during the handshake returns
     * at once (a socket that opens later is aborted).
     */
    private WebSocket openSocket(String url, LinkedBlockingQueue<Object> queue) throws Exception {
        HttpClient http = client.httpClient();
        WebSocket.Builder wsBuilder = http.newWebSocketBuilder()
                .connectTimeout(handshakeTimeout);
        headers.forEach(wsBuilder::header);
        CompletableFuture<WebSocket> pending = wsBuilder.buildAsync(URI.create(url), new Listener(queue));

        long deadline = System.nanoTime() + handshakeTimeout.toNanos() + TimeUnit.SECONDS.toNanos(1);
        while (true) {
            if (closed.get()) {
                pending.thenAccept(WebSocket::abort);
                throw new StopStream();
            }
            try {
                return pending.get(50, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                if (System.nanoTime() > deadline) {
                    pending.thenAccept(WebSocket::abort);
                    throw new TimeoutException("handshake timed out");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                pending.thenAccept(WebSocket::abort);
                throw new StopStream();
            }
        }
    }

    /** Parse one frame, returning null when it isn't a JSON object. */
    private JsonNode parse(String message) {
        try {
            JsonNode node = client.objectMapper().readTree(message);
            return node != null && node.isObject() ? node : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static NewsdataResponse toResponse(JsonNode node) {
        return new NewsdataResponse(
                node.path("status").asText(null),
                NewsDataApiClient.totalResultsOf(node),
                node.get("results"),
                NewsDataApiClient.nextPageOf(node),
                null);
    }

    private static boolean isPositive(Duration d) {
        return d != null && !d.isZero() && !d.isNegative();
    }

    /**
     * Classify a connection failure.
     *
     * <p>On a refusal the server accepts the handshake, sends one error
     * response ({@code {"status":"error","results":{"message":...,"code":...}}})
     * and closes. Close 1008 is permanent: bad API key, unknown
     * registration_id, or no market access for a market registration
     * ({@code Unauthorized}, {@code InvalidRequest}), exhausted
     * credits ({@code ApiLimitExceeded}, {@code ApiKeyLimitExceeded}), or too
     * many devices on one registration_id ({@code DeviceLimitExceeded}); the
     * close reason is that bare code. Those always throw. Every other close
     * code — 1011 (server error), 1013 (the client read too slowly) — is
     * transient: it throws only when reconnect is disabled, otherwise it is
     * logged so the caller backs off and retries. The handshake-status check
     * is defensive, for proxies in front of the server.
     */
    private void handleFailure(Throwable err, String logUrl, Refusal refusal) {
        NewsdataWebSocketAuthException auth = permanentAuthError(err, refusal);
        if (auth != null) throw auth;
        if (!reconnect) throw transientError(err, refusal);
        client.logFromWebSocket("warn", "connection to " + logUrl + " failed ("
                + (refusal != null && refusal.message != null ? refusal.message : err) + ")");
    }

    /**
     * The auth error to throw if {@code err} is permanent, else null. Close
     * code 1008 is the permanent signal; the handshake check is defensive.
     */
    private static NewsdataWebSocketAuthException permanentAuthError(Throwable err, Refusal refusal) {
        if (err instanceof WebSocketHandshakeException) {
            int status = ((WebSocketHandshakeException) err).getResponse().statusCode();
            if (status == 401 || status == 403) {
                return new NewsdataWebSocketAuthException("connection rejected", err);
            }
            return null;
        }
        if (err instanceof PolicyViolation) {
            String reason = ((PolicyViolation) err).reason;
            String message = refusal != null && refusal.message != null ? refusal.message
                    : (reason.isEmpty() ? "connection rejected" : reason);
            String code = refusal != null && refusal.code != null ? refusal.code
                    : (reason.isEmpty() ? null : reason);
            return new NewsdataWebSocketAuthException(message, err,
                    refusal != null ? refusal.raw : null, code);
        }
        return null;
    }

    /** Wrap a transient failure; used only when reconnect is disabled. */
    private static NewsdataWebSocketException transientError(Throwable err, Refusal refusal) {
        if (refusal != null) {
            return new NewsdataWebSocketException(
                    refusal.message != null ? refusal.message : "connection closed",
                    err, refusal.raw, refusal.code);
        }
        if (err instanceof WebSocketHandshakeException) {
            int status = ((WebSocketHandshakeException) err).getResponse().statusCode();
            return new NewsdataWebSocketException("handshake failed (HTTP " + status + ")", err);
        }
        if (err instanceof AbnormalClose) {
            return new NewsdataWebSocketException("connection closed", err);
        }
        if (err instanceof KeepaliveTimeout) {
            return new NewsdataWebSocketException(err.getMessage(), err);
        }
        return new NewsdataWebSocketException("connection error: " + err, err);
    }

    private static Throwable unwrap(Throwable e) {
        Throwable t = e;
        while ((t instanceof CompletionException || t instanceof java.util.concurrent.ExecutionException)
                && t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }

    private void closeActive() {
        WebSocket socket = active;
        active = null;
        if (socket != null && !socket.isOutputClosed()) {
            try {
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "");
            } catch (Exception ignored) {
                socket.abort();
            }
        }
    }

    /**
     * Close the active connection, ending any in-flight {@link #stream} at
     * once — from any thread, also while it connects or waits to reconnect.
     */
    @Override
    public void close() {
        closed.set(true);
        LinkedBlockingQueue<Object> queue = activeQueue;
        if (queue != null) queue.offer(STOP);
        WebSocket socket = active;
        if (socket != null) socket.abort();
        active = null;
    }

    /** The server's error response, kept until the close that follows it. */
    private static final class Refusal {
        final String raw;
        final String message;
        final String code;

        Refusal(String raw, JsonNode node) {
            this.raw = raw;
            JsonNode results = node.path("results");
            this.message = results.isTextual() ? results.asText()
                    : textOrNull(results.path("message"));
            this.code = textOrNull(results.path("code"));
        }

        private static String textOrNull(JsonNode node) {
            return node.isTextual() && !node.asText().isEmpty() ? node.asText() : null;
        }
    }

    /** Bridges the callback listener onto the blocking queue the stream reads. */
    private final class Listener implements WebSocket.Listener {
        private final LinkedBlockingQueue<Object> queue;
        private final StringBuilder buffer = new StringBuilder();

        Listener(LinkedBlockingQueue<Object> queue) {
            this.queue = queue;
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                queue.offer(buffer.toString());
                buffer.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
            queue.offer(PONG);
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            if (statusCode == WebSocket.NORMAL_CLOSURE) {
                queue.offer(NORMAL_CLOSE);
            } else if (statusCode == Constants.WS_POLICY_VIOLATION) {
                queue.offer(new PolicyViolation(reason == null ? "" : reason));
            } else {
                queue.offer(new AbnormalClose("connection closed (" + statusCode + ")"));
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            queue.offer(error);
        }
    }

    /** Close code 1008 — a permanent rejection; the reason is the bare error code. */
    private static final class PolicyViolation extends RuntimeException {
        private static final long serialVersionUID = 1L;

        final String reason;

        PolicyViolation(String reason) {
            super(reason.isEmpty() ? "connection rejected" : reason);
            this.reason = reason;
        }
    }

    /** Any other non-normal close — transient. */
    private static final class AbnormalClose extends RuntimeException {
        private static final long serialVersionUID = 1L;

        AbnormalClose(String message) { super(message); }
    }

    /** Nothing came back after a keepalive ping: the connection is dead. Transient. */
    private static final class KeepaliveTimeout extends RuntimeException {
        private static final long serialVersionUID = 1L;

        KeepaliveTimeout() { super("connection lost: no reply to the keepalive ping"); }
    }

    /** Internal control-flow marker: the handler (or close()) stopped the stream. */
    private static final class StopStream extends RuntimeException {
        private static final long serialVersionUID = 1L;

        StopStream() { super(null, null, false, false); }
    }
}
