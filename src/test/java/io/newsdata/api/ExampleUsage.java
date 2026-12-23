package io.newsdata.api;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;

import io.newsdata.api.exception.NewsdataApiException;
import io.newsdata.api.exception.NewsdataAuthException;
import io.newsdata.api.exception.NewsdataException;
import io.newsdata.api.exception.NewsdataRateLimitException;
import io.newsdata.api.exception.NewsdataValidationException;
import io.newsdata.api.exception.NewsdataWebSocketAuthException;

/**
 * Compile-only example showing the public API surface. Not a runnable test —
 * lives under src/test so it doesn't ship in the artifact jar.
 */
@SuppressWarnings({"unused", "PMD.SystemPrintln"})
final class ExampleUsage {

    private ExampleUsage() {}

    static void simpleNews() {
        NewsDataApiClient client = NewsDataApiClient.builder()
                .apiKey(System.getenv("NEWSDATA_API_KEY"))
                .build();

        NewsdataResponse resp = client.newsV2(Params.of()
                .with("q", "bitcoin")
                .with("country", List.of("us", "gb"))
                .with("language", List.of("en")));

        for (ArticleV2 article : resp.articlesV2(client.objectMapper())) {
            System.out.println(article.title() + " - " + article.url());
        }
    }

    static void typedErrorHandling() {
        NewsDataApiClient client = NewsDataApiClient.builder()
                .apiKey(System.getenv("NEWSDATA_API_KEY"))
                .timeout(Duration.ofSeconds(15))
                .maxRetries(3)
                .retryBackoff(Duration.ofSeconds(2))
                .build();
        try {
            client.newsV2(Params.of().with("q", "news"));
        } catch (NewsdataValidationException e) {
            System.out.println("Invalid param " + e.param() + ": " + e.getMessage());
        } catch (NewsdataAuthException e) {
            System.out.println("Auth failed: HTTP " + e.statusCode());
        } catch (NewsdataRateLimitException e) {
            System.out.println("Rate limited; retry after " + e.retryAfter() + "s");
        } catch (NewsdataException e) {
            System.out.println("Request failed: " + e.getMessage());
        }
    }

    static void scrollAndPaginate() {
        NewsDataApiClient client = NewsDataApiClient.builder()
                .apiKey(System.getenv("NEWSDATA_API_KEY"))
                .build();

        // Merged scroll, capped at 200 articles.
        NewsdataResponse merged = client.scrollAll(
                Endpoint.NEWS_V2,
                Params.of().with("q", "news"),
                200);

        // Lazy Stream, one page at a time. Composes with .limit / .takeWhile.
        try (Stream<NewsdataResponse> stream = client.paginate(
                Endpoint.NEWS_V2, Params.of().with("q", "news"))) {
            stream.limit(5)
                  .forEach(page -> System.out.println(
                          page.articlesV2(client.objectMapper()).size() + " articles"));
        }
    }

    static void countEndpoint() {
        NewsDataApiClient client = NewsDataApiClient.builder()
                .apiKey(System.getenv("NEWSDATA_API_KEY"))
                .build();

        // from_date / to_date are optional on the v2 count endpoints.
        NewsdataResponse resp = client.countNewsV2(Params.of()
                .with("from_date", "2024-01-01")
                .with("to_date", "2024-01-31")
                .with("q", "election"));

        // totalResults() is the overall count; results() is a list of
        // per-interval counts (daily unless "interval" says otherwise),
        // each with "date_time" and "count".
        System.out.println(resp.totalResults());
        for (JsonNode bucket : resp.results()) {
            System.out.println(bucket.path("date_time").asText() + ": "
                    + bucket.path("count").asLong());
        }
    }

    /** Apple and Microsoft listings, followed by the market demo query. */
    private static final List<String> DEMO_MARKET_IDS = List.of("aapl-us-vy", "msft-us-vy");

    /**
     * Real-time news streaming, until interrupted (Ctrl-C).
     *
     * <p>Articles are matched by a registered query. If NEWSDATA_REGISTRATION_ID
     * is set, that query is streamed directly; otherwise a demo query is
     * registered first and its registration_id printed, so it can be reused on
     * the next run. The demo query is a news query (q="pizza"); set
     * NEWSDATA_WS_TYPE=market for a financial-market query instead (market_id
     * aapl-us-vy and msft-us-vy, which needs market access on the plan).
     * Market articles also carry the tickers they mention.
     *
     * <p>The registration is kept when the stream stops. Remove it once it is
     * no longer needed with {@code ws.websocketDelete(registrationId)}.
     */
    static void webSocketStream() {
        NewsDataApiClient client = NewsDataApiClient.builder()
                .apiKey(System.getenv("NEWSDATA_API_KEY"))
                .build();
        NewsDataApiWebSocket ws = new NewsDataApiWebSocket(client);

        String envId = System.getenv("NEWSDATA_REGISTRATION_ID");
        String registrationId = envId != null && !envId.isEmpty()
                ? envId : registerDemoQuery(client, ws);

        // Stop cleanly on Ctrl-C: the hook closes the socket, which ends
        // stream() below, and waits for it to return before the JVM exits.
        Thread streaming = Thread.currentThread();
        Thread stopOnInterrupt = new Thread(() -> {
            System.out.println("stopping");
            ws.close();
            try {
                streaming.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Runtime.getRuntime().addShutdownHook(stopOnInterrupt);

        System.out.println("streaming " + registrationId + " — Ctrl-C to stop");
        try {
            ws.stream(registrationId, response -> {
                for (ArticleV2 a : response.articlesV2(client.objectMapper())) {
                    // market articles also list the tickers they mention
                    List<String> tickers = a.ticker();
                    String prefix = tickers == null || tickers.isEmpty()
                            ? "" : "[" + String.join(", ", tickers) + "] ";
                    System.out.println(prefix + a.title() + " - " + a.url());
                }
                return true;
            });
            System.out.println("stopped");
        } catch (NewsdataWebSocketAuthException e) {
            // A refusal is never handed to the handler as news: the server's
            // explanation arrives here with its code (Unauthorized,
            // ApiLimitExceeded, DeviceLimitExceeded, ...), also when a market
            // query's plan has no market access.
            System.err.println("rejected (" + e.errorCode() + "): " + e.getMessage());
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(stopOnInterrupt);
            } catch (IllegalStateException shuttingDown) {
                // Ctrl-C: the JVM is already shutting down and the hook is running.
            }
        }
    }

    /**
     * Register the demo query — a market query when NEWSDATA_WS_TYPE=market,
     * otherwise q="pizza" — and return its registration_id. Registering an
     * identical query again answers HTTP 409 with the existing id in the
     * response body: reuse it instead of failing.
     */
    private static String registerDemoQuery(NewsDataApiClient client, NewsDataApiWebSocket ws) {
        String query;
        NewsdataResponse resp;
        try {
            if ("market".equals(System.getenv("NEWSDATA_WS_TYPE"))) {
                query = "market_id=" + String.join(",", DEMO_MARKET_IDS);
                resp = ws.websocketRegisterMarket(Params.of().with("market_id", DEMO_MARKET_IDS));
            } else {
                query = "q=\"pizza\"";
                resp = ws.websocketRegisterNews(Params.of().with("q", "pizza"));
            }
        } catch (NewsdataApiException e) {
            String existing = e.statusCode() == 409 ? registrationIdFrom(client, e.responseBody()) : "";
            if (existing.isEmpty()) throw e;
            System.out.println("query already registered; reusing " + existing);
            return existing;
        }
        String id = resp.results().path("registration_id").asText();
        System.out.println("registered demo query " + query + " -> " + id);
        return id;
    }

    /** results.registration_id of a raw error body, or "" when absent or unreadable. */
    private static String registrationIdFrom(NewsDataApiClient client, String body) {
        if (body == null || body.isEmpty()) return "";
        try {
            return client.objectMapper().readTree(body).path("results").path("registration_id").asText();
        } catch (JsonProcessingException e) {
            return "";
        }
    }
}
