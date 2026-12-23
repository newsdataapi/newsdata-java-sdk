package io.newsdata.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import io.newsdata.api.exception.NewsdataRateLimitException;
import io.newsdata.api.exception.NewsdataValidationException;
import io.newsdata.api.exception.NewsdataWebSocketAuthException;
import io.newsdata.api.exception.NewsdataWebSocketException;

/** Real-time WebSocket tests, against a local RFC 6455 mock. */
class NewsDataApiWebSocketTest {

    private HttpServer httpServer;
    private String baseUrl;

    @BeforeEach
    void startHttp() throws IOException {
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.start();
        // baseUrl is the API root; the endpoint paths carry the version.
        baseUrl = "http://127.0.0.1:" + httpServer.getAddress().getPort() + "/api/";
    }

    @AfterEach
    void stopHttp() {
        if (httpServer != null) httpServer.stop(0);
    }

    private void handle(String path, HttpHandler handler) {
        httpServer.createContext("/api/1/" + path, handler);
    }

    /** The real-time management endpoints live under API version 2. */
    private void handleV2(String path, HttpHandler handler) {
        httpServer.createContext("/api/2/" + path, handler);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private NewsDataApiClient client() {
        return NewsDataApiClient.builder().apiKey("key").baseUrl(baseUrl).build();
    }

    private static String articleFrame(String id, String title) {
        return "{\"status\":\"success\",\"total_results\":1,\"results\":"
                + "[{\"id\":\"" + id + "\",\"title\":\"" + title + "\"}]}";
    }

    @Test
    @Timeout(20)
    void streamsResponsesAsTheyArrive() throws Exception {
        try (MockWebSocketServer server = new MockWebSocketServer(101, (session, n) -> {
            try {
                session.sendText(articleFrame("a1", "one"));
                session.sendText(articleFrame("a2", "two"));
                session.hold(500);
            } catch (IOException ignored) {
                // client closed
            }
        })) {
            var ws = NewsDataApiWebSocket.builder(client())
                    .baseUrl(server.url()).reconnect(false).build();

            List<String> titles = new CopyOnWriteArrayList<>();
            ws.stream("reg-1", response -> {
                titles.add(response.results().get(0).path("title").asText());
                return titles.size() < 2; // stop after the second
            });

            assertEquals(List.of("one", "two"), titles);
        }
    }

    @Test
    @Timeout(20)
    void sendsApiKeyAndRegistrationIdInQuery() throws Exception {
        try (MockWebSocketServer server = new MockWebSocketServer(101, (session, n) -> {
            try {
                session.sendText(articleFrame("a1", "one"));
                session.hold(300);
            } catch (IOException ignored) {
                // client closed
            }
        })) {
            var ws = NewsDataApiWebSocket.builder(client())
                    .baseUrl(server.url()).reconnect(false).build();
            ws.stream("reg-42", response -> false);

            String query = server.queries().get(0);
            assertTrue(query.contains("apikey=key"), "query missing apikey: " + query);
            assertTrue(query.contains("registration_id=reg-42"), "query missing id: " + query);
        }
    }

    @Test
    @Timeout(20)
    void skipsMalformedFrames() throws Exception {
        try (MockWebSocketServer server = new MockWebSocketServer(101, (session, n) -> {
            try {
                session.sendText("not json at all");
                session.sendText(articleFrame("a1", "one"));
                session.hold(300);
            } catch (IOException ignored) {
                // client closed
            }
        })) {
            var ws = NewsDataApiWebSocket.builder(client())
                    .baseUrl(server.url()).reconnect(false).build();

            List<String> seen = new CopyOnWriteArrayList<>();
            ws.stream("reg-1", response -> {
                seen.add(response.results().get(0).path("title").asText());
                return false;
            });

            assertEquals(List.of("one"), seen, "the malformed frame should be skipped");
        }
    }

    @Test
    @Timeout(20)
    void handshake401IsPermanentAndNotRetried() throws Exception {
        try (MockWebSocketServer server = new MockWebSocketServer(401, (session, n) -> { })) {
            // reconnect stays ON to prove a permanent rejection is not retried.
            var ws = NewsDataApiWebSocket.builder(client())
                    .baseUrl(server.url())
                    .reconnectDelay(Duration.ofMillis(5))
                    .build();

            assertThrows(NewsdataWebSocketAuthException.class,
                    () -> ws.stream("reg-1", response -> true));
            assertEquals(1, server.connectionCount(),
                    "a permanent rejection must not retry");
        }
    }

    @Test
    @Timeout(20)
    void policyViolationCloseIsPermanent() throws Exception {
        try (MockWebSocketServer server = new MockWebSocketServer(101, (session, n) -> {
            try {
                session.sendClose(1008, "quota exhausted");
                session.hold(200);
            } catch (IOException ignored) {
                // client closed
            }
        })) {
            var ws = NewsDataApiWebSocket.builder(client())
                    .baseUrl(server.url())
                    .reconnectDelay(Duration.ofMillis(5))
                    .build();

            var err = assertThrows(NewsdataWebSocketAuthException.class,
                    () -> ws.stream("reg-1", response -> true));
            assertTrue(err.getMessage().contains("quota exhausted"),
                    "should carry the close reason, got: " + err.getMessage());
            assertEquals(1, server.connectionCount());
        }
    }

    @Test
    @Timeout(20)
    void transientHandshakeStopsWhenReconnectDisabled() throws Exception {
        try (MockWebSocketServer server = new MockWebSocketServer(500, (session, n) -> { })) {
            var ws = NewsDataApiWebSocket.builder(client())
                    .baseUrl(server.url()).reconnect(false).build();

            var err = assertThrows(NewsdataWebSocketException.class,
                    () -> ws.stream("reg-1", response -> true));
            assertTrue(!(err instanceof NewsdataWebSocketAuthException),
                    "a 500 handshake is transient, not an auth error");
        }
    }

    @Test
    @Timeout(30)
    void reconnectsAfterTransientDrop() throws Exception {
        try (MockWebSocketServer server = new MockWebSocketServer(101, (session, n) -> {
            try {
                if (n == 1) {
                    session.sendClose(1011, "server restart"); // transient
                    return;
                }
                session.sendText(articleFrame("a1", "after-reconnect"));
                session.hold(300);
            } catch (IOException ignored) {
                // client closed
            }
        })) {
            var ws = NewsDataApiWebSocket.builder(client())
                    .baseUrl(server.url())
                    .reconnectDelay(Duration.ofMillis(10))
                    .reconnectDelayMax(Duration.ofMillis(50))
                    .build();

            AtomicReference<String> got = new AtomicReference<>();
            ws.stream("reg-1", response -> {
                got.set(response.results().get(0).path("title").asText());
                return false;
            });

            assertEquals("after-reconnect", got.get());
            assertTrue(server.connectionCount() >= 2,
                    "should have reconnected, connections=" + server.connectionCount());
        }
    }

    @Test
    void rejectsEmptyRegistrationId() {
        var ws = new NewsDataApiWebSocket(client());
        assertThrows(NewsdataValidationException.class,
                () -> ws.stream("", response -> true));
    }

    @Test
    void rejectsNullHandler() {
        var ws = new NewsDataApiWebSocket(client());
        assertThrows(NewsdataValidationException.class, () -> ws.stream("reg-1", null));
    }

    // ---- refusals: the server's error frame ----------------------------------
    // On a refusal the server accepts the handshake, sends ONE error frame and
    // closes. The frame never reaches the handler; it is raised with the close.

    private static String errorFrame(String code, String message) {
        return "{\"status\":\"error\",\"results\":{\"message\":\"" + message
                + "\",\"code\":\"" + code + "\"}}";
    }

    @Test
    @Timeout(20)
    void aRefusedStreamRaisesTheServerMessageAndNeverCallsTheHandler() throws Exception {
        String message = "Your API key is invalid or the registration was not found.";
        try (MockWebSocketServer server = new MockWebSocketServer(101, (session, n) -> {
            try {
                session.sendText(errorFrame("Unauthorized", message));
                session.sendClose(1008, "Unauthorized");
                session.hold(200);
            } catch (IOException ignored) {
                // client closed
            }
        })) {
            // reconnect stays on: a permanent rejection must not be retried.
            var ws = NewsDataApiWebSocket.builder(client())
                    .baseUrl(server.url())
                    .reconnectDelay(Duration.ofMillis(5))
                    .build();
            AtomicInteger handled = new AtomicInteger();

            var err = assertThrows(NewsdataWebSocketAuthException.class,
                    () -> ws.stream("reg-1", response -> {
                        handled.incrementAndGet();
                        return true;
                    }));

            assertEquals(message, err.getMessage());
            assertEquals("Unauthorized", err.errorCode());
            assertTrue(err.responseBody() != null && err.responseBody().contains("\"Unauthorized\""),
                    "responseBody: " + err.responseBody());
            assertEquals(0, handled.get(), "the error frame must not be handed over as news");
            assertEquals(1, server.connectionCount());
        }
    }

    @Test
    @Timeout(20)
    void anErrorFrameThenClose1011WithReconnectOffRaisesAStreamError() throws Exception {
        try (MockWebSocketServer server = new MockWebSocketServer(101, (session, n) -> {
            try {
                session.sendText(errorFrame("ServerError", "Something went wrong on our side."));
                session.sendClose(1011, "ServerError");
                session.hold(200);
            } catch (IOException ignored) {
                // client closed
            }
        })) {
            var ws = NewsDataApiWebSocket.builder(client())
                    .baseUrl(server.url())
                    .reconnect(false)
                    .build();
            AtomicInteger handled = new AtomicInteger();

            var err = assertThrows(NewsdataWebSocketException.class,
                    () -> ws.stream("reg-1", response -> {
                        handled.incrementAndGet();
                        return true;
                    }));

            assertFalse(err instanceof NewsdataWebSocketAuthException, "1011 is transient");
            assertEquals("Something went wrong on our side.", err.getMessage());
            assertEquals("ServerError", err.errorCode());
            assertEquals(0, handled.get());
        }
    }

    @Test
    @Timeout(20)
    void anErrorFrameThenANormalCloseEndsQuietlyWithReconnectOff() throws Exception {
        // A clean close is not an error, even after an error frame.
        try (MockWebSocketServer server = new MockWebSocketServer(101, (session, n) -> {
            try {
                session.sendText(errorFrame("ServerError", "closing"));
                session.sendClose(1000, "");
                session.hold(200);
            } catch (IOException ignored) {
                // client closed
            }
        })) {
            var ws = NewsDataApiWebSocket.builder(client())
                    .baseUrl(server.url())
                    .reconnect(false)
                    .build();
            AtomicInteger handled = new AtomicInteger();

            ws.stream("reg-1", response -> {
                handled.incrementAndGet();
                return true;
            });

            assertEquals(0, handled.get());
        }
    }

    // ---- reconnect delay --------------------------------------------------------

    private static final Pattern RECONNECTING_IN = Pattern.compile("reconnecting .* in (\\d+)ms");

    @Test
    @Timeout(30)
    void theReconnectDelayResetsOnConnectButGrowsWhileTheServerRefuses() throws Exception {
        List<Long> delays = new CopyOnWriteArrayList<>();
        NewsDataApiClient logging = NewsDataApiClient.builder()
                .apiKey("key").baseUrl(baseUrl)
                .logger((level, message) -> {
                    Matcher m = RECONNECTING_IN.matcher(message);
                    if (m.find()) delays.add(Long.parseLong(m.group(1)));
                })
                .build();
        try (MockWebSocketServer server = new MockWebSocketServer(101, (session, n) -> {
            try {
                if (n <= 3) { // accept, refuse, close 1011
                    session.sendText(errorFrame("ServerError", "temporarily unavailable"));
                    session.sendClose(1011, "ServerError");
                } else if (n == 4) { // a healthy connection that drops
                    session.sendClose(1011, "restart");
                } else {
                    session.sendText(articleFrame("a1", "finally"));
                }
                session.hold(300);
            } catch (IOException ignored) {
                // client closed
            }
        })) {
            var ws = NewsDataApiWebSocket.builder(logging)
                    .baseUrl(server.url())
                    .reconnectDelay(Duration.ofMillis(20))
                    .reconnectDelayMax(Duration.ofSeconds(5))
                    .build();

            ws.stream("reg-1", response -> !"success".equals(response.status()));

            // 20, 40, 80: refused connections keep backing off. 20: a connection
            // the server did not refuse resets the delay.
            assertEquals(List.of(20L, 40L, 80L, 20L), delays);
        }
    }

    // ---- close() from another thread ----------------------------------------

    /** Run {@code ws.stream} on a daemon thread; the latch opens when it returns. */
    private static CountDownLatch streamInBackground(NewsDataApiWebSocket ws) {
        CountDownLatch done = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            try {
                ws.stream("reg-1", response -> true);
            } catch (RuntimeException ignored) {
                // the outcome is checked through the latch
            } finally {
                done.countDown();
            }
        });
        t.setDaemon(true);
        t.start();
        return done;
    }

    @Test
    @Timeout(30)
    void closeFromAnotherThreadEndsAnIdleStream() throws Exception {
        try (MockWebSocketServer server = new MockWebSocketServer(101, (session, n) -> session.hold(15_000))) {
            var ws = NewsDataApiWebSocket.builder(client()).baseUrl(server.url()).build();
            CountDownLatch done = streamInBackground(ws);
            for (int i = 0; i < 100 && server.connectionCount() == 0; i++) Thread.sleep(20);
            Thread.sleep(200); // connected and idle

            ws.close();

            assertTrue(done.await(1, TimeUnit.SECONDS), "stream() was still blocked 1 s after close()");
        }
    }

    @Test
    @Timeout(30)
    void closeDuringTheHandshakeEndsTheStream() throws Exception {
        // Accepts the TCP connection but never answers the upgrade request.
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            var ws = NewsDataApiWebSocket.builder(client())
                    .baseUrl("ws://127.0.0.1:" + silent.getLocalPort() + "/ws/event")
                    .handshakeTimeout(Duration.ofSeconds(10))
                    .build();
            CountDownLatch done = streamInBackground(ws);
            Thread.sleep(300); // handshake in progress

            ws.close();

            assertTrue(done.await(1, TimeUnit.SECONDS), "stream() was still blocked 1 s after close()");
        }
    }

    // ---- keepalive --------------------------------------------------------------

    @Test
    @Timeout(30)
    void aConnectionThatStopsAnsweringIsDroppedByTheKeepalive() throws Exception {
        // The server goes silent and never answers pings: a half-open connection.
        try (MockWebSocketServer server = new MockWebSocketServer(101, (session, n) -> session.hold(10_000))) {
            var ws = NewsDataApiWebSocket.builder(client())
                    .baseUrl(server.url())
                    .reconnect(false)
                    .pingInterval(Duration.ofMillis(200))
                    .pingTimeout(Duration.ofMillis(200))
                    .build();

            long started = System.nanoTime();
            var err = assertThrows(NewsdataWebSocketException.class,
                    () -> ws.stream("reg-1", response -> true));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertFalse(err instanceof NewsdataWebSocketAuthException);
            assertTrue(elapsedMs < 5_000, "dead connection noticed after " + elapsedMs + " ms");
        }
    }

    @Test
    @Timeout(30)
    void aQuietConnectionThatAnswersPingsKeepsStreaming() throws Exception {
        try (MockWebSocketServer server = new MockWebSocketServer(101, (session, n) -> {
            session.answerPings();
            session.hold(1_000); // quiet for longer than pingInterval + pingTimeout
            try {
                session.sendText(articleFrame("a1", "late news"));
            } catch (IOException ignored) {
                // client closed
            }
            session.hold(500);
        })) {
            var ws = NewsDataApiWebSocket.builder(client())
                    .baseUrl(server.url())
                    .reconnect(false)
                    .pingInterval(Duration.ofMillis(200))
                    .pingTimeout(Duration.ofMillis(200))
                    .build();
            AtomicReference<String> got = new AtomicReference<>();

            ws.stream("reg-1", response -> {
                got.set(response.results().get(0).path("title").asText());
                return false;
            });

            assertEquals("late news", got.get());
            assertEquals(1, server.connectionCount(), "a quiet connection is not dropped");
            assertTrue(server.pingsReceived() >= 2, "pings sent: " + server.pingsReceived());
        }
    }

    // ---- query management -------------------------------------------------

    private static final String REGISTERED =
            "{\"status\":\"success\",\"results\":{\"registration_id\":\"reg-9\"}}";

    /**
     * Mock the {@code feed} ({@code news} or {@code market}) register endpoint;
     * each request's decoded query goes into {@code queries}.
     */
    private void captureRegister(String feed, List<String> queries) {
        handleV2("websocket/register/" + feed, exchange -> {
            queries.add(exchange.getRequestURI().getQuery());
            respond(exchange, 200, REGISTERED);
        });
    }

    /**
     * Mock every register endpoint (the context also matches the paths below
     * it) and count the requests that reach one.
     */
    private AtomicInteger countRegister() {
        AtomicInteger calls = new AtomicInteger();
        handleV2("websocket/register", exchange -> {
            calls.incrementAndGet();
            respond(exchange, 200, REGISTERED);
        });
        return calls;
    }

    /** The decoded query's parameters, split on '&'. */
    private static Set<String> pairs(String query) {
        return new HashSet<>(Arrays.asList(query.split("&")));
    }

    @Test
    void websocketRegisterNewsPostsToTheNewsEndpointWithoutNewsType() {
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> query = new AtomicReference<>();
        handleV2("websocket/register/news", exchange -> {
            method.set(exchange.getRequestMethod());
            query.set(exchange.getRequestURI().getQuery());
            respond(exchange, 200, REGISTERED);
        });

        var response = client().websocketRegisterNews(
                Params.of().with("q", "bitcoin").with("category", "business"));

        assertEquals("POST", method.get());
        assertFalse(query.get().contains("news_type"), query.get());
        var sent = pairs(query.get());
        assertTrue(sent.contains("q=bitcoin"), query.get());
        assertTrue(sent.contains("category=business"), query.get());
        assertEquals("reg-9", response.results().path("registration_id").asText());
    }

    @Test
    void websocketRegisterNewsWithRawQuerySendsItsParameters() {
        AtomicReference<String> query = new AtomicReference<>();
        handleV2("websocket/register/news", exchange -> {
            query.set(exchange.getRequestURI().getQuery());
            respond(exchange, 200, REGISTERED);
        });

        client().websocketRegisterNews(Params.of().with("rawQuery", "q=bitcoin&language=en"));

        assertTrue(query.get().contains("q=bitcoin"), query.get());
        assertTrue(query.get().contains("language=en"), query.get());
    }

    @Test
    void websocketRegisterNewsRejectsACallerSuppliedNewsType() {
        AtomicInteger calls = countRegister();

        var market = assertThrows(NewsdataValidationException.class,
                () -> client().websocketRegisterNews(Params.of().with("q", "x").with("news_type", "market")));
        assertEquals("news_type", market.param());
        // The endpoint selects the feed, so no news_type value is accepted.
        var news = assertThrows(NewsdataValidationException.class,
                () -> client().websocketRegisterNews(Params.of().with("q", "x").with("news_type", "news")));
        assertEquals("news_type", news.param());
        assertEquals(0, calls.get(), "nothing may be sent");
    }

    @Test
    void websocketRegisterNewsRejectsMarketId() {
        AtomicInteger calls = countRegister();

        var err = assertThrows(NewsdataValidationException.class,
                () -> client().websocketRegisterNews(
                        Params.of().with("market_id", List.of("aapl-us-vy"))));
        assertEquals("market_id", err.param());
        assertEquals(0, calls.get(), "nothing may be sent");
    }

    @Test
    void websocketRegisterMarketPostsToTheMarketEndpointWithoutNewsType() {
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> query = new AtomicReference<>();
        handleV2("websocket/register/market", exchange -> {
            method.set(exchange.getRequestMethod());
            query.set(exchange.getRequestURI().getQuery());
            respond(exchange, 200, REGISTERED);
        });

        var response = client().websocketRegisterMarket(Params.of()
                .with("market_id", List.of("aapl-us-vy", "msft-us-vy"))
                .with("image", true));

        assertEquals("POST", method.get());
        assertFalse(query.get().contains("news_type"), query.get());
        var sent = pairs(query.get());
        assertTrue(sent.contains("market_id=aapl-us-vy,msft-us-vy"), query.get());
        assertTrue(sent.contains("image=1"), query.get());
        assertTrue(sent.contains("apikey=key"), query.get());
        assertEquals("reg-9", response.results().path("registration_id").asText());
    }

    @Test
    void websocketRegisterMarketAcceptsEveryMarketFilter() {
        List<String> queries = new CopyOnWriteArrayList<>();
        captureRegister("market", queries);

        for (String name : Constants.FILTERS.get("websocket_register_market")) {
            Object value = Constants.BOOL_PARAMS.contains(name) ? true
                    : name.equals("sentiment_score") ? 50 : "x";
            var params = Params.of().with(name, value);
            if (name.equals("sentiment_score")) params.put("sentiment", "positive");
            client().websocketRegisterMarket(params);
        }

        assertEquals(23, queries.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"category", "exclude_category", "region"})
    void websocketRegisterMarketRejectsNewsOnlyFilters(String name) {
        AtomicInteger calls = countRegister();

        var err = assertThrows(NewsdataValidationException.class,
                () -> client().websocketRegisterMarket(
                        Params.of().with("q", "earnings").with(name, "x")));
        assertEquals(name, err.param());
        assertEquals(0, calls.get(), "nothing may be sent");
    }

    @Test
    void unsupportedFilterErrorNamesTheRegisterEndpoint() {
        AtomicInteger calls = countRegister();

        var market = assertThrows(NewsdataValidationException.class,
                () -> client().websocketRegisterMarket(
                        Params.of().with("market_id", "aapl-us-vy").with("category", "business")));
        assertEquals("unsupported parameter for the websocket_register_market endpoint: category", market.getMessage());
        var news = assertThrows(NewsdataValidationException.class,
                () -> client().websocketRegisterNews(Params.of().with("market_id", "aapl-us-vy")));
        assertEquals("unsupported parameter for the websocket_register_news endpoint: market_id", news.getMessage());
        assertEquals(0, calls.get(), "nothing may be sent");
    }

    @Test
    void websocketRegisterMarketRejectsACallerSuppliedNewsType() {
        AtomicInteger calls = countRegister();

        for (String value : List.of("market", "news")) {
            var err = assertThrows(NewsdataValidationException.class,
                    () -> client().websocketRegisterMarket(
                            Params.of().with("q", "x").with("news_type", value)));
            assertEquals("news_type", err.param());
        }
        assertEquals(0, calls.get(), "nothing may be sent");
    }

    // Each register method checks rawQuery against its own keys: an off-list
    // key inside rawQuery is rejected exactly like an off-list parameter.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "market | q=earnings&category=business      | category",
            "market | q=earnings&exclude_category=sports | exclude_category",
            "market | q=earnings&region=london           | region",
            "market | news_type=news&q=earnings          | news_type",
            "news   | market_id=aapl-us-vy               | market_id",
            "news   | news_type=market&q=earnings        | news_type",
    })
    void registerRawQueryTakesOnlyItsOwnParameters(String type, String rawQuery, String param) {
        AtomicInteger calls = countRegister();
        var params = Params.of().with("rawQuery", rawQuery);

        var err = assertThrows(NewsdataValidationException.class, () -> {
            if (type.equals("market")) {
                client().websocketRegisterMarket(params);
            } else {
                client().websocketRegisterNews(params);
            }
        });
        assertEquals(param, err.param());
        assertEquals(0, calls.get(), "nothing may be sent");
    }

    @Test
    void websocketRegisterMarketWithRawQuerySendsItsParameters() {
        AtomicReference<String> query = new AtomicReference<>();
        handleV2("websocket/register/market", exchange -> {
            query.set(exchange.getRequestURI().getQuery());
            respond(exchange, 200, REGISTERED);
        });

        client().websocketRegisterMarket(
                Params.of().with("rawQuery", "q=earnings&market_id=aapl-us-vy"));

        var sent = pairs(query.get());
        assertTrue(sent.contains("q=earnings"), query.get());
        assertTrue(sent.contains("market_id=aapl-us-vy"), query.get());
    }

    @Test
    void websocketRegisterMarketKeepsTheSharedValidationRules() {
        AtomicInteger calls = countRegister();

        assertThrows(NewsdataValidationException.class,
                () -> client().websocketRegisterMarket(
                        Params.of().with("q", "a").with("q_in_title", "b")));
        assertThrows(NewsdataValidationException.class,
                () -> client().websocketRegisterMarket(
                        Params.of().with("q", "a").with("sentiment_score", 50)));
        assertEquals(0, calls.get(), "nothing may be sent");
    }

    @Test
    void webSocketClassRegisterMethodsPostToTheirOwnEndpoints() {
        List<String> news = new CopyOnWriteArrayList<>();
        List<String> market = new CopyOnWriteArrayList<>();
        captureRegister("news", news);
        captureRegister("market", market);

        try (NewsDataApiWebSocket ws = new NewsDataApiWebSocket(client())) {
            ws.websocketRegisterNews(Params.of().with("q", "pizza"));
            ws.websocketRegisterMarket(Params.of().with("market_id", List.of("aapl-us-vy")));
        }

        assertEquals(1, news.size());
        assertTrue(pairs(news.get(0)).contains("q=pizza"), news.get(0));
        assertEquals(1, market.size());
        assertTrue(pairs(market.get(0)).contains("market_id=aapl-us-vy"), market.get(0));
    }

    // ---- deprecated websocketRegister ---------------------------------------

    @Test
    void deprecatedRegisterIsMarkedForRemoval() throws Exception {
        for (Class<?> cls : List.of(NewsDataApiClient.class, NewsDataApiWebSocket.class)) {
            Deprecated deprecated = cls.getMethod("websocketRegister", Map.class)
                    .getAnnotation(Deprecated.class);
            assertTrue(deprecated != null, cls.getSimpleName() + ".websocketRegister is deprecated");
            assertTrue(deprecated.forRemoval(), cls.getSimpleName() + ".websocketRegister is for removal");
            assertEquals("", deprecated.since(), "no release is named yet");

            for (String name : List.of("websocketRegisterNews", "websocketRegisterMarket")) {
                assertTrue(cls.getMethod(name, Map.class).getAnnotation(Deprecated.class) == null,
                        cls.getSimpleName() + "." + name + " is not deprecated");
            }
        }
    }

    @Test
    void deprecatedRegisterKeepsTheNewsSignature() throws Exception {
        for (Class<?> cls : List.of(NewsDataApiClient.class, NewsDataApiWebSocket.class)) {
            Method old = cls.getMethod("websocketRegister", Map.class);
            Method news = cls.getMethod("websocketRegisterNews", Map.class);
            assertEquals(news.getReturnType(), old.getReturnType());
            assertEquals(List.of(news.getParameterTypes()), List.of(old.getParameterTypes()));
            assertEquals(List.of(news.getExceptionTypes()), List.of(old.getExceptionTypes()));
        }
    }

    @Test
    @SuppressWarnings("removal")   // the deprecated method is the subject under test
    void deprecatedRegisterStillRegistersNews() {
        List<String> queries = new CopyOnWriteArrayList<>();
        captureRegister("news", queries);

        var fromClient = client().websocketRegister(
                Params.of().with("q", "pizza").with("category", "business"));
        assertEquals("reg-9", fromClient.results().path("registration_id").asText());
        try (NewsDataApiWebSocket ws = new NewsDataApiWebSocket(client())) {
            var fromWs = ws.websocketRegister(
                    Params.of().with("q", "pizza").with("category", "business"));
            assertEquals("reg-9", fromWs.results().path("registration_id").asText());
        }

        assertEquals(2, queries.size());
        for (String query : queries) {
            assertTrue(pairs(query).containsAll(Set.of("q=pizza", "category=business")), query);
            assertFalse(query.contains("news_type"), query);
        }
    }

    @Test
    @SuppressWarnings("removal")   // the deprecated method is the subject under test
    void deprecatedRegisterTakesOnlyTheNewsParameters() {
        AtomicInteger calls = countRegister();

        var newsType = assertThrows(NewsdataValidationException.class,
                () -> client().websocketRegister(Params.of().with("q", "x").with("news_type", "market")));
        assertEquals("news_type", newsType.param());
        var rawNewsType = assertThrows(NewsdataValidationException.class,
                () -> client().websocketRegister(Params.of().with("rawQuery", "news_type=market&q=x")));
        assertEquals("news_type", rawNewsType.param());
        var marketId = assertThrows(NewsdataValidationException.class,
                () -> client().websocketRegister(Params.of().with("market_id", "aapl-us-vy")));
        assertEquals("market_id", marketId.param());
        try (NewsDataApiWebSocket ws = new NewsDataApiWebSocket(client())) {
            var wsNewsType = assertThrows(NewsdataValidationException.class,
                    () -> ws.websocketRegister(Params.of().with("q", "x").with("news_type", "news")));
            assertEquals("news_type", wsNewsType.param());
        }
        assertEquals(0, calls.get(), "nothing may be sent");
    }

    @Test
    void websocketFetchUsesGet() {
        AtomicReference<String> method = new AtomicReference<>();
        handleV2("websocket/fetch", exchange -> {
            method.set(exchange.getRequestMethod());
            respond(exchange, 200,
                    "{\"status\":\"success\",\"total_results\":0,\"results\":[]}");
        });

        client().websocketFetch();
        assertEquals("GET", method.get());
    }

    @Test
    void websocketFetchReturnsOneFlatEntryPerQuery() {
        handleV2("websocket/fetch", exchange -> respond(exchange, 200,
                "{\"status\":\"success\",\"total_results\":1,\"results\":[{"
                        + "\"registration_id\":\"reg-9\",\"active_clients\":2,"
                        + "\"last_used\":\"2026-11-20T10:15:00Z\","
                        + "\"stream_type\":\"news\",\"query\":{\"q\":\"pizza\"}},{"
                        + "\"registration_id\":\"reg-10\",\"active_clients\":0,"
                        + "\"last_used\":null,\"stream_type\":\"market\","
                        + "\"query\":{\"market_id\":\"aapl-us-vy\"}}]}"));

        var response = client().websocketFetch();

        assertEquals(1, response.totalResults());
        assertTrue(response.results().isArray(), "results should be a flat array");
        var entry = response.results().get(0);
        assertEquals("reg-9", entry.path("registration_id").asText());
        assertEquals(2, entry.path("active_clients").asInt());
        assertEquals("2026-11-20T10:15:00Z", entry.path("last_used").asText());
        assertEquals("news", entry.path("stream_type").asText());
        assertEquals("pizza", entry.path("query").path("q").asText());
        var market = response.results().get(1);
        assertEquals("reg-10", market.path("registration_id").asText());
        assertEquals("market", market.path("stream_type").asText());
        assertEquals("aapl-us-vy", market.path("query").path("market_id").asText());
    }

    @Test
    void websocketDeleteUsesDelete() {
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> query = new AtomicReference<>();
        handleV2("websocket/delete", exchange -> {
            method.set(exchange.getRequestMethod());
            query.set(exchange.getRequestURI().getQuery());
            respond(exchange, 200, "{\"status\":\"success\",\"results\":{\"deleted\":true}}");
        });

        client().websocketDelete("reg-9");

        assertEquals("DELETE", method.get());
        assertTrue(query.get().contains("registration_id=reg-9"), query.get());
    }

    @Test
    void websocketDeleteRejectsEmptyId() {
        assertThrows(NewsdataValidationException.class, () -> client().websocketDelete(""));
    }

    @Test
    void resultlessSuccessStillSucceedsOnWebsocketEndpoints() {
        handleV2("websocket/delete", exchange ->
                respond(exchange, 200, "{\"status\":\"success\"}"));

        var response = client().websocketDelete("reg-9");
        assertEquals("success", response.status());
    }

    // ---- API version 2 ----------------------------------------------------
    // The real-time service moved to API version 2: the management endpoints
    // sit under /2/, and a registration takes the v2 filter vocabulary only.

    @Test
    void websocketEndpointsAreUnderApiVersion2() {
        assertEquals("2/websocket/register/news",
                Constants.ENDPOINT_PATHS.get("websocket_register_news"));
        assertEquals("2/websocket/register/market",
                Constants.ENDPOINT_PATHS.get("websocket_register_market"));
        assertEquals("2/websocket/fetch", Constants.ENDPOINT_PATHS.get("websocket_fetch"));
        assertEquals("2/websocket/delete", Constants.ENDPOINT_PATHS.get("websocket_delete"));
    }

    @Test
    @SuppressWarnings("removal")   // the deprecated constant is the subject under test
    void deprecatedNewsTypeConstantKeepsItsValue() throws Exception {
        assertEquals("news", Constants.WS_NEWS_TYPE);
        Deprecated deprecated = Constants.class.getField("WS_NEWS_TYPE").getAnnotation(Deprecated.class);
        assertTrue(deprecated != null && deprecated.forRemoval(), "WS_NEWS_TYPE is deprecated for removal");
    }

    @Test
    void marketRegisterFiltersAreTheNewsFiltersAdjusted() {
        var expected = new HashSet<>(Constants.FILTERS.get("websocket_register_news"));
        expected.removeAll(Set.of("category", "exclude_category", "region"));
        expected.add("market_id");

        var market = Constants.FILTERS.get("websocket_register_market");
        assertEquals(expected, market);
        assertEquals(23, market.size());
        assertFalse(market.contains("news_type"));
        assertFalse(Constants.FILTERS.get("websocket_register_news").contains("news_type"));
        for (String name : List.of("from_date", "to_date", "page", "size", "sort")) {
            assertFalse(market.contains(name), name + " does not apply to a standing query");
        }
    }

    @Test
    @SuppressWarnings("removal")   // the deprecated identifier is checked too
    void registerEndpointIdentifiersAreTheTwoPostEndpoints() throws Exception {
        assertEquals("websocket_register_news", Endpoint.WEBSOCKET_REGISTER_NEWS.key());
        assertEquals("websocket_register_market", Endpoint.WEBSOCKET_REGISTER_MARKET.key());
        for (Endpoint e : List.of(Endpoint.WEBSOCKET_REGISTER_NEWS, Endpoint.WEBSOCKET_REGISTER_MARKET)) {
            assertEquals("POST", Constants.ENDPOINT_METHODS.get(e.key()), e.name());
            assertTrue(Constants.RESULTS_OPTIONAL.contains(e.key()), e.name());
        }
        // The deprecated identifier registers news, as the news one does.
        assertEquals(Endpoint.WEBSOCKET_REGISTER_NEWS.key(), Endpoint.WEBSOCKET_REGISTER.key());
        Deprecated deprecated = Endpoint.class.getField("WEBSOCKET_REGISTER").getAnnotation(Deprecated.class);
        assertTrue(deprecated != null && deprecated.forRemoval(), "WEBSOCKET_REGISTER is deprecated for removal");
    }

    @Test
    void registerTakesTheV2FilterNames() {
        var filters = Constants.FILTERS.get("websocket_register_news");
        for (String name : List.of(
                "q_in_title", "q_in_meta", "exclude_country", "exclude_category",
                "exclude_language", "source_url", "exclude_source_url",
                "source_priority", "content", "remove_duplicate", "exclude_field")) {
            assertTrue(filters.contains(name), name + " should be a register filter");
        }
        for (String name : List.of(
                "qintitle", "qinmeta", "excludecountry", "excludecategory",
                "excludelanguage", "domain", "domainurl", "excludedomain",
                "excludedomainurl", "prioritydomain", "full_content",
                "removeduplicate", "excludefield")) {
            assertTrue(!filters.contains(name), name + " should no longer be a register filter");
        }
        // Still no date or paging filters on a standing query.
        for (String name : List.of("from_date", "to_date", "page", "size", "sort")) {
            assertTrue(!filters.contains(name), name + " does not apply to a standing query");
        }
    }

    @Test
    void registerRejectsAV1FilterName() {
        assertThrows(NewsdataValidationException.class,
                () -> client().websocketRegisterNews(Params.of().with("qInTitle", "pizza")));
    }

    @Test
    void registerKeepsTheV2SourceUrlMutexGroup() {
        assertThrows(NewsdataValidationException.class,
                () -> client().websocketRegisterNews(Params.of()
                        .with("source_url", "a.com")
                        .with("exclude_source_url", "b.com")));
    }

    // RegistrationLimitExceeded means every registration slot the plan allows
    // is in use. It is never retried, but keeps the base exception: it is about
    // slots, not credits, so there is no dedicated subclass.
    @Test
    void registrationLimitExceededKeepsTheBaseException() {
        AtomicInteger calls = new AtomicInteger();
        handleV2("websocket/register/news", exchange -> {
            calls.incrementAndGet();
            respond(exchange, 429, "{\"status\":\"error\",\"results\":{"
                    + "\"message\":\"limit\",\"code\":\"RegistrationLimitExceeded\"}}");
        });

        NewsDataApiClient client = NewsDataApiClient.builder()
                .apiKey("key").baseUrl(baseUrl)
                .maxRetries(5).retryBackoff(Duration.ofMillis(1))
                .retryBackoffMax(Duration.ofMillis(1))
                .build();

        var err = assertThrows(NewsdataRateLimitException.class,
                () -> client.websocketRegisterNews(Params.of().with("q", "x")));
        assertEquals(NewsdataRateLimitException.class, err.getClass(),
                "registration slots are not credits, so no subclass applies");
        assertEquals(1, calls.get(), "a full registration set must not retry");
    }
}
