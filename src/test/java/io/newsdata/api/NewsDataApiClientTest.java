package io.newsdata.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import io.newsdata.api.exception.NewsdataApiException;
import io.newsdata.api.exception.NewsdataAuthException;
import io.newsdata.api.exception.NewsdataException;
import io.newsdata.api.exception.NewsdataNetworkException;
import io.newsdata.api.exception.NewsdataRateLimitException;
import io.newsdata.api.exception.NewsdataValidationException;

/**
 * Client tests using Java's built-in {@link HttpServer} as a local mock —
 * no WireMock or external dep needed.
 */
class NewsDataApiClientTest {

    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        // baseUrl is the API root; the endpoint paths carry the version.
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/";
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    /** Mount a handler for a v1 endpoint path; the version prefix is added. */
    private void handle(String path, HttpHandler handler) {
        server.createContext("/api/1/" + path, handler);
    }

    /** Mount a handler at an exact path under the API root, version included. */
    private void handlePath(String path, HttpHandler handler) {
        server.createContext("/api/" + path, handler);
    }

    private static String successBody(String resultsJson) {
        return "{\"status\":\"success\",\"results\":" + resultsJson + "}";
    }

    private static void respond(HttpExchange exchange, int status, String body, String... headers) throws IOException {
        for (int i = 0; i + 1 < headers.length; i += 2) {
            exchange.getResponseHeaders().add(headers[i], headers[i + 1]);
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private NewsDataApiClient.Builder defaultBuilder() {
        return NewsDataApiClient.builder().apiKey("key").baseUrl(baseUrl);
    }

    @Test
    void successfulRequestReturnsResponse() {
        AtomicReference<String> capturedQuery = new AtomicReference<>();
        handle("latest", exchange -> {
            capturedQuery.set(exchange.getRequestURI().getQuery());
            respond(exchange, 200, successBody("[{\"article_id\":\"1\",\"title\":\"a\"}]"));
        });
        var client = defaultBuilder().build();
        var resp = client.latest(Params.of().with("q", "x"));
        var articles = resp.articles(client.objectMapper());
        assertEquals(1, articles.size());
        assertEquals("a", articles.get(0).title());
        assertTrue(capturedQuery.get().contains("apikey=key"));
        assertTrue(capturedQuery.get().contains("q=x"));
    }

    @Test
    void authError401Thrown() {
        handle("latest", exchange -> respond(exchange, 401,
                "{\"status\":\"error\",\"results\":{\"message\":\"bad key\"}}"));
        var client = defaultBuilder().build();
        var ex = assertThrows(NewsdataAuthException.class,
                () -> client.latest(Params.of().with("q", "x")));
        assertEquals(401, ex.statusCode());
    }

    @Test
    void rateLimitRetriesThenThrows() {
        AtomicInteger calls = new AtomicInteger();
        handle("latest", exchange -> {
            int n = calls.incrementAndGet();
            String retry = (n == 2) ? "7" : "0";
            respond(exchange, 429, "{\"status\":\"error\"}", "Retry-After", retry);
        });
        var client = defaultBuilder()
                .maxRetries(2)
                .retryBackoff(Duration.ofMillis(1))
                .retryBackoffMax(Duration.ofMillis(1))
                .build();
        var ex = assertThrows(NewsdataRateLimitException.class,
                () -> client.latest(Params.of().with("q", "x")));
        assertEquals(7, ex.retryAfter());
        assertEquals(2, calls.get());
    }

    @Test
    void serverErrorRetriedThenSucceeds() {
        AtomicInteger calls = new AtomicInteger();
        handle("latest", exchange -> {
            if (calls.incrementAndGet() == 1) {
                respond(exchange, 503, "{\"status\":\"error\"}");
            } else {
                respond(exchange, 200,
                        successBody("[{\"article_id\":\"1\",\"title\":\"recovered\"}]"));
            }
        });
        var client = defaultBuilder()
                .maxRetries(3)
                .retryBackoff(Duration.ofMillis(1))
                .build();
        var resp = client.latest(Params.of().with("q", "x"));
        var articles = resp.articles(client.objectMapper());
        assertEquals("recovered", articles.get(0).title());
        assertEquals(2, calls.get());
    }

    @Test
    void scrollAllMergesResultsAcrossPages() {
        String[] pages = {
                "{\"status\":\"success\",\"totalResults\":3,\"nextPage\":\"p2\",\"results\":[{\"article_id\":\"1\",\"title\":\"a\"},{\"article_id\":\"2\",\"title\":\"b\"}]}",
                "{\"status\":\"success\",\"totalResults\":3,\"results\":[{\"article_id\":\"3\",\"title\":\"c\"}]}"
        };
        AtomicInteger calls = new AtomicInteger();
        handle("latest", exchange -> respond(exchange, 200, pages[calls.getAndIncrement()]));
        var client = defaultBuilder().paginationDelay(Duration.ZERO).build();
        var merged = client.scrollAll(Endpoint.LATEST, Params.of().with("q", "x"), 0);
        assertEquals(3, merged.articles(client.objectMapper()).size());
        assertEquals(2, calls.get());
    }

    @Test
    void scrollAllHonorsMaxResults() {
        handle("latest", exchange -> respond(exchange, 200,
                "{\"status\":\"success\",\"nextPage\":\"p2\",\"results\":[{\"article_id\":\"1\",\"title\":\"a\"},{\"article_id\":\"2\",\"title\":\"b\"}]}"));
        var client = defaultBuilder().paginationDelay(Duration.ZERO).build();
        var merged = client.scrollAll(Endpoint.LATEST, Params.of().with("q", "x"), 1);
        assertEquals(1, merged.articles(client.objectMapper()).size());
    }

    @Test
    void scrollAllRejectsANegativeMaxResultsWithoutARequest() {
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            respond(exchange, 200, "{\"status\":\"success\",\"results\":[]}");
        });
        var client = defaultBuilder().paginationDelay(Duration.ZERO).build();

        var ex = assertThrows(NewsdataValidationException.class,
                () -> client.scrollAll(Endpoint.LATEST, Params.of().with("q", "x"), -1));
        assertEquals("maxResults must be 0 (no cap) or positive (got -1)", ex.getMessage());
        assertEquals("maxResults", ex.param());
        assertEquals(0, requests.get());
    }

    @Test
    void scrollAllWithZeroMaxResultsFollowsEveryPage() {
        String[] pages = {
                "{\"status\":\"success\",\"nextPage\":\"p2\",\"results\":[{\"article_id\":\"1\"},{\"article_id\":\"2\"}]}",
                "{\"status\":\"success\",\"nextPage\":\"p3\",\"results\":[{\"article_id\":\"3\"}]}",
                "{\"status\":\"success\",\"results\":[{\"article_id\":\"4\"}]}"
        };
        AtomicInteger calls = new AtomicInteger();
        handle("latest", exchange -> respond(exchange, 200, pages[calls.getAndIncrement()]));
        var client = defaultBuilder().paginationDelay(Duration.ZERO).build();
        var merged = client.scrollAll(Endpoint.LATEST, Params.of().with("q", "x"), 0);
        assertEquals(4, merged.results().size());
        assertEquals(3, calls.get());
    }

    @Test
    void paginateYieldsEachPage() {
        String[] pages = {
                "{\"status\":\"success\",\"nextPage\":\"p2\",\"results\":[{\"article_id\":\"1\",\"title\":\"a\"}]}",
                "{\"status\":\"success\",\"results\":[{\"article_id\":\"2\",\"title\":\"b\"}]}"
        };
        AtomicInteger calls = new AtomicInteger();
        handle("latest", exchange -> respond(exchange, 200, pages[calls.getAndIncrement()]));
        var client = defaultBuilder().paginationDelay(Duration.ZERO).build();

        List<String> seen = new ArrayList<>();
        client.paginate(Endpoint.LATEST, Params.of().with("q", "x"))
                .forEach(resp -> resp.articles(client.objectMapper())
                        .forEach(a -> seen.add(a.title())));
        assertEquals(List.of("a", "b"), seen);
    }

    @Test
    void paginateLimitStopsEarly() {
        String[] pages = {
                "{\"status\":\"success\",\"nextPage\":\"p2\",\"results\":[{\"article_id\":\"1\",\"title\":\"a\"}]}",
                "{\"status\":\"success\",\"nextPage\":\"p3\",\"results\":[{\"article_id\":\"2\",\"title\":\"b\"}]}",
                "{\"status\":\"success\",\"nextPage\":\"p4\",\"results\":[{\"article_id\":\"3\",\"title\":\"c\"}]}"
        };
        AtomicInteger calls = new AtomicInteger();
        handle("latest", exchange -> respond(exchange, 200, pages[calls.getAndIncrement()]));
        var client = defaultBuilder().paginationDelay(Duration.ZERO).build();

        long seen = client.paginate(Endpoint.LATEST, Params.of().with("q", "x"))
                .limit(2)
                .count();
        assertEquals(2, seen);
        // Stream.limit may pull 2 or 3 elements depending on impl; both
        // are acceptable, so we don't assert on calls here.
    }

    @Test
    void paginateWaitsOnlyBetweenPages() {
        String[] pages = {
                "{\"status\":\"success\",\"nextPage\":\"p2\",\"results\":[{\"article_id\":\"1\"}]}",
                "{\"status\":\"success\",\"nextPage\":\"p3\",\"results\":[{\"article_id\":\"2\"}]}",
                "{\"status\":\"success\",\"nextPage\":\"p4\",\"results\":[{\"article_id\":\"3\"}]}"
        };
        AtomicInteger calls = new AtomicInteger();
        handle("latest", exchange -> respond(exchange, 200, pages[calls.getAndIncrement()]));
        var client = defaultBuilder().paginationDelay(Duration.ofMillis(1500)).build();

        List<Long> handedOverAt = new ArrayList<>();
        long start = System.nanoTime();
        client.paginate(Endpoint.LATEST, Params.of().with("q", "x"))
                .limit(2)
                .forEach(resp -> handedOverAt.add((System.nanoTime() - start) / 1_000_000));
        long totalMs = (System.nanoTime() - start) / 1_000_000;

        assertEquals(2, handedOverAt.size());
        assertTrue(handedOverAt.get(0) < 1000,
                "the first page is handed over at once, not after the delay: " + handedOverAt.get(0) + " ms");
        assertTrue(handedOverAt.get(1) >= 1400,
                "the delay still separates the pages: " + handedOverAt.get(1) + " ms");
        assertTrue(totalMs < 2500,
                "no wait after the last page taken: " + totalMs + " ms");
        assertEquals(2, calls.get(), "only the pages taken are fetched");
    }

    @Test
    void emptyApiKeyRejected() {
        assertThrows(NewsdataValidationException.class,
                () -> NewsDataApiClient.builder().apiKey("").build());
    }

    @Test
    void redactApiKeyHidesKey() {
        assertEquals(
                "https://newsdata.io/api/1/latest?apikey=REDACTED&q=foo",
                NewsDataApiClient.redactApiKey(
                        "https://newsdata.io/api/1/latest?apikey=SECRET&q=foo"));
    }

    @Test
    void typedErrorsFormCatchableHierarchy() {
        handle("latest", exchange -> respond(exchange, 401, "{\"status\":\"error\"}"));
        var client = defaultBuilder().build();
        try {
            client.latest(Params.of().with("q", "x"));
            fail("expected exception");
        } catch (NewsdataException e) {
            assertTrue(e instanceof NewsdataAuthException);
            assertTrue(e instanceof NewsdataApiException);
        }
    }

    @Test
    void articleFieldsDecodeFromSnakeCase() {
        handle("latest", exchange -> respond(exchange, 200,
                successBody("[{\"article_id\":\"a1\",\"title\":\"t\",\"link\":\"l\","
                        + "\"ai_tag\":[\"x\",\"y\"],\"sentiment\":\"positive\","
                        + "\"source_priority\":1}]")));
        var client = defaultBuilder().build();
        var resp = client.latest(Params.of().with("q", "x"));
        var art = resp.articles(client.objectMapper()).get(0);
        assertEquals("a1", art.articleId());
        assertEquals("t", art.title());
        assertEquals("l", art.link());
        assertEquals(List.of("x", "y"), art.aiTag());
        assertEquals("positive", art.sentiment());
        assertEquals(1, art.sourcePriority());
    }

    // Market results carry both `symbol` and `market_id`; the two are separate
    // response fields and both decode onto Article.
    @Test
    void articleDecodesSymbolAndMarketId() {
        handle("market", exchange -> respond(exchange, 200,
                successBody("[{\"article_id\":\"m1\",\"symbol\":[\"AAPL\",\"MSFT\"],"
                        + "\"market_id\":[\"NASDAQ:AAPL\",\"NASDAQ:MSFT\"]}]")));
        var client = defaultBuilder().build();
        var resp = client.market(Params.of().with("market_id", "AAPL"));
        var art = resp.articles(client.objectMapper()).get(0);
        assertEquals(List.of("AAPL", "MSFT"), art.symbol());
        assertEquals(List.of("NASDAQ:AAPL", "NASDAQ:MSFT"), art.marketId());
    }

    @Test
    void articleSymbolAndMarketIdAreNullWhenAbsent() {
        handle("latest", exchange -> respond(exchange, 200,
                successBody("[{\"article_id\":\"a1\",\"title\":\"t\"}]")));
        var client = defaultBuilder().build();
        var art = client.latest(Params.of().with("q", "x"))
                .articles(client.objectMapper()).get(0);
        assertNull(art.symbol());
        assertNull(art.marketId());
    }

    // A 429 covers a burst limit, a rate limit, and exhausted API credits.
    // Only the first two are worth retrying.
    @Test
    void quotaExhausted429IsNotRetried() {
        // One context, driven by a mutable code so the loop can reuse it.
        AtomicReference<String> code = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        handle("latest", exchange -> {
            calls.incrementAndGet();
            respond(exchange, 429,
                    "{\"status\":\"error\",\"results\":{\"message\":\"limit\",\"code\":\""
                            + code.get() + "\"}}");
        });
        var client = defaultBuilder()
                .retryBackoff(Duration.ofMillis(1))
                .retryBackoffMax(Duration.ofMillis(1))
                .build();

        for (String c : List.of("ApiLimitExceeded", "ApiKeyLimitExceeded")) {
            code.set(c);
            calls.set(0);
            assertThrows(NewsdataRateLimitException.class,
                    () -> client.latest(Params.of().with("q", "x")));
            assertEquals(1, calls.get(), c + " must not be retried");
        }
    }

    @Test
    void transient429StillRetries() {
        AtomicInteger calls = new AtomicInteger();
        handle("latest", exchange -> {
            if (calls.incrementAndGet() == 1) {
                respond(exchange, 429,
                        "{\"status\":\"error\",\"results\":{\"message\":\"slow\",\"code\":\"RateLimitExceeded\"}}");
                return;
            }
            respond(exchange, 200, successBody("[{\"article_id\":\"1\",\"title\":\"ok\"}]"));
        });
        var client = defaultBuilder()
                .retryBackoff(Duration.ofMillis(1))
                .retryBackoffMax(Duration.ofMillis(1))
                .build();

        var resp = client.latest(Params.of().with("q", "x"));
        assertEquals("success", resp.status());
        assertEquals(2, calls.get());
    }

    @Test
    void countReturnsAggregateMap() {
        handle("count", exchange -> respond(exchange, 200,
                "{\"status\":\"success\",\"results\":{\"total\":42,\"hour\":{\"00\":1}}}"));
        var client = defaultBuilder().build();
        var resp = client.count(Params.of()
                .with("from_date", "2024-01-01")
                .with("to_date", "2024-01-02"));
        var agg = resp.aggregate(client.objectMapper());
        assertNotNull(agg);
        assertEquals(42, agg.get("total"));
        assertEquals(0, resp.articles(client.objectMapper()).size());
    }

    @Test
    void parseRetryAfterAcceptsIntegerSeconds() {
        assertEquals(7, NewsDataApiClient.parseRetryAfter("7"));
        assertEquals(0, NewsDataApiClient.parseRetryAfter("-1"));
        assertEquals(0, NewsDataApiClient.parseRetryAfter(""));
        assertEquals(0, NewsDataApiClient.parseRetryAfter(null));
    }

    // ---- 429 Retry-After --------------------------------------------------

    private static final String SLOW_DOWN =
            "{\"status\":\"error\",\"results\":{\"message\":\"slow down\",\"code\":\"RateLimitExceeded\"}}";

    @Test
    @Timeout(10)
    void retryAfterLongerThanRetryBackoffMaxThrowsAtOnce() {
        AtomicInteger calls = new AtomicInteger();
        handle("latest", exchange -> {
            calls.incrementAndGet();
            respond(exchange, 429, SLOW_DOWN, "Retry-After", "615");
        });
        // retryBackoffMax stays at its 60 s default.
        var client = defaultBuilder().maxRetries(3).retryBackoff(Duration.ofMillis(1)).build();

        long started = System.nanoTime();
        var err = assertThrows(NewsdataRateLimitException.class,
                () -> client.latest(Params.of().with("q", "x")));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertEquals(615, err.retryAfter());
        assertEquals(1, calls.get(), "the 615 s wait is left to the caller");
        assertTrue(elapsedMs < 2_000, "took " + elapsedMs + " ms");
    }

    @Test
    @Timeout(10)
    void retryAfterZeroWaitsOneSecondBeforeRetrying() {
        AtomicInteger calls = new AtomicInteger();
        handle("latest", exchange -> {
            if (calls.incrementAndGet() == 1) {
                respond(exchange, 429, SLOW_DOWN, "Retry-After", "0");
            } else {
                respond(exchange, 200, successBody("[{\"title\":\"recovered\"}]"));
            }
        });
        var client = defaultBuilder().maxRetries(3).retryBackoff(Duration.ofMillis(1)).build();

        long started = System.nanoTime();
        var resp = client.latest(Params.of().with("q", "x"));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertEquals("recovered", resp.results().get(0).path("title").asText());
        assertEquals(2, calls.get());
        assertTrue(elapsedMs >= 990, "retried after " + elapsedMs + " ms; Retry-After + 1 s expected");
    }

    // ---- which endpoints page ----------------------------------------------

    @ParameterizedTest
    @EnumSource(value = Endpoint.class, names = {
            "SOURCES", "SOURCES_V2", "WEBSOCKET_REGISTER_NEWS", "WEBSOCKET_REGISTER_MARKET",
            "WEBSOCKET_REGISTER", "WEBSOCKET_FETCH", "WEBSOCKET_DELETE"})
    void pagingHelpersRejectEndpointsThatDoNotPageWithoutARequest(Endpoint endpoint) {
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            respond(exchange, 200, "{\"status\":\"success\",\"results\":[]}");
        });
        var client = defaultBuilder().paginationDelay(Duration.ZERO).build();

        var scroll = assertThrows(NewsdataValidationException.class,
                () -> client.scrollAll(endpoint, Params.of(), 0));
        assertEquals("scrollAll is not supported for the " + endpoint.key() + " endpoint",
                scroll.getMessage());
        var paginate = assertThrows(NewsdataValidationException.class,
                () -> client.paginate(endpoint, Params.of()).count());
        assertEquals("paginate is not supported for the " + endpoint.key() + " endpoint",
                paginate.getMessage());
        assertEquals(0, requests.get());
    }

    @Test
    void pageableEndpointsAreTheNewsAndCountEndpoints() {
        assertEquals(java.util.Set.of(
                "latest", "archive", "crypto", "market", "count", "crypto_count", "market_count",
                "news_v2", "market_v2", "crypto_v2",
                "count_news_v2", "count_market_v2", "count_crypto_v2"),
                Constants.PAGEABLE_ENDPOINTS);
    }

    // ---- rawQuery across pages --------------------------------------------

    /** Two v2 pages: the first points at cursor p2, the second ends. */
    private List<String> twoV2Pages() {
        List<String> queries = new CopyOnWriteArrayList<>();
        handlePath("2/news", exchange -> {
            queries.add(exchange.getRequestURI().getQuery());
            if (queries.size() == 1) {
                respond(exchange, 200, "{\"status\":\"success\",\"total_results\":2,"
                        + "\"results\":[{\"id\":\"a\"}],\"next_page\":\"p2\"}");
            } else {
                respond(exchange, 200, "{\"status\":\"success\",\"total_results\":2,"
                        + "\"results\":[{\"id\":\"b\"}],\"next_page\":null}");
            }
        });
        return queries;
    }

    @Test
    void scrollAllWithRawQueryFollowsThePageCursor() {
        List<String> queries = twoV2Pages();
        var client = defaultBuilder().paginationDelay(Duration.ZERO).build();

        var merged = client.scrollAll(Endpoint.NEWS_V2,
                Params.of().with("rawQuery", "q=bitcoin&language=en"), 0);

        assertEquals(2, merged.results().size());
        assertEquals(2, queries.size());
        assertTrue(queries.get(1).contains("page=p2"), queries.get(1));
        assertTrue(queries.get(1).contains("q=bitcoin"), queries.get(1));
    }

    @Test
    void paginateWithRawQueryFollowsThePageCursor() {
        List<String> queries = twoV2Pages();
        var client = defaultBuilder().paginationDelay(Duration.ZERO).build();

        long pages;
        try (var stream = client.paginate(Endpoint.NEWS_V2,
                Params.of().with("rawQuery", "q=bitcoin&language=en"))) {
            pages = stream.count();
        }

        assertEquals(2, pages);
        assertTrue(queries.get(1).contains("page=p2"), queries.get(1));
        assertTrue(queries.get(1).contains("language=en"), queries.get(1));
    }

    // ---- error messages never carry the API key ----------------------------

    @Test
    void aMalformedBaseUrlIsRejectedWithoutTheKey() {
        var err = assertThrows(NewsdataValidationException.class, () -> NewsDataApiClient.builder()
                .apiKey("SECRET-KEY-123")
                .baseUrl("https://newsdata.io/api /")
                .build());
        assertFalse(err.getMessage().contains("SECRET-KEY-123"), err.getMessage());
    }

    @Test
    @Timeout(10)
    void networkErrorsNameTheCauseWithoutTheKey() throws IOException {
        int port;
        try (ServerSocket unused = new ServerSocket(0)) {
            port = unused.getLocalPort(); // nothing listens here once closed
        }
        var client = NewsDataApiClient.builder()
                .apiKey("SECRET-KEY-123")
                .baseUrl("http://127.0.0.1:" + port + "/api/")
                .maxRetries(1)
                .build();

        var err = assertThrows(NewsdataNetworkException.class,
                () -> client.latest(Params.of().with("q", "x")));

        assertFalse(err.getMessage().endsWith("null"), err.getMessage());
        assertTrue(err.getMessage().contains("ConnectException"), err.getMessage());
        assertFalse(err.getMessage().contains("SECRET-KEY-123"), err.getMessage());
    }
}
