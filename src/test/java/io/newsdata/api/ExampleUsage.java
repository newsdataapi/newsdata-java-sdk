package io.newsdata.api;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;

import io.newsdata.api.exception.NewsdataAuthException;
import io.newsdata.api.exception.NewsdataException;
import io.newsdata.api.exception.NewsdataRateLimitException;
import io.newsdata.api.exception.NewsdataValidationException;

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
}
