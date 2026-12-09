package io.newsdata.api;

import java.net.http.HttpHeaders;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.newsdata.api.exception.NewsdataException;

/**
 * Top-level envelope returned by every endpoint.
 *
 * <p>{@code results} is held as a raw {@link JsonNode} because its shape
 * varies by endpoint:
 * <ul>
 *   <li>the news endpoints ({@code newsV2}, {@code marketV2}, {@code cryptoV2},
 *       and the v1 {@code latest}, {@code archive}, {@code crypto},
 *       {@code market}) return an array of articles;
 *   <li>the v2 count endpoints return an array of per-interval counts, each
 *       with {@code date_time} and {@code count}, and the overall count in
 *       {@link #totalResults()};
 *   <li>the v1 count endpoints return one aggregate object when called without
 *       an {@code interval}, and an array of per-interval counts with one.
 * </ul>
 * Use {@link #articlesV2(ObjectMapper)} / {@link #articles(ObjectMapper)} /
 * {@link #aggregate(ObjectMapper)} to decode it into a typed shape.
 * {@code articlesV2} decodes the v2 article layout, which the real-time
 * stream also carries; {@code articles} decodes the v1 one.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class NewsdataResponse {
    private final String status;
    private final int totalResults;
    private final JsonNode results;
    private final String nextPage;
    private final HttpHeaders headers;

    public NewsdataResponse(String status, int totalResults, JsonNode results, String nextPage,
                            HttpHeaders headers) {
        this.status = status;
        this.totalResults = totalResults;
        this.results = results;
        this.nextPage = nextPage;
        this.headers = headers;
    }

    /** {@code "success"} on a normal response. */
    public String status() { return status; }

    /** Total result count claimed by the API. */
    public int totalResults() { return totalResults; }

    /** Raw {@code results} JSON. Use {@link #articlesV2}, {@link #articles} or {@link #aggregate}. */
    public JsonNode results() { return results; }

    /** Cursor for the next page, or {@code null} when none. */
    public String nextPage() { return nextPage; }

    /**
     * HTTP response headers, when the client was built with
     * {@code includeHeaders=true}; otherwise {@code null}.
     */
    public HttpHeaders headers() { return headers; }

    /**
     * Decode {@code results} as a list of articles. Returns an empty list
     * when {@code results} is empty or not an array (e.g. a v1 count called
     * without an {@code interval}). A count response's per-interval list is
     * not articles: read it through {@link #results()}; decoding it as
     * articles yields one empty article per interval.
     *
     * @throws NewsdataException when the articles cannot be decoded; the
     *         decoding error is the cause
     */
    public List<Article> articles(ObjectMapper mapper) {
        if (results == null || !results.isArray()) return Collections.emptyList();
        try {
            return mapper.treeToValue(results, mapper.getTypeFactory().constructCollectionType(List.class, Article.class));
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new NewsdataException("could not decode the articles: " + e.getMessage(), e);
        }
    }

    /**
     * Decode {@code results} as a list of v2 articles — the layout of the v2
     * endpoints and of the real-time stream. Returns an empty list when
     * {@code results} is empty or not an array (e.g. a v1 count called
     * without an {@code interval}). A count response's per-interval list is
     * not articles: read it through {@link #results()}; decoding it as
     * articles yields one empty article per interval.
     *
     * <p>Use {@link #articles(ObjectMapper)} instead for the v1 endpoints,
     * whose articles spell the same data differently ({@code link},
     * {@code pubDate}, {@code article_id}).
     *
     * @param mapper the mapper to decode with
     * @return the articles, never {@code null}
     * @throws NewsdataException when the articles cannot be decoded; the
     *         decoding error is the cause
     */
    public List<ArticleV2> articlesV2(ObjectMapper mapper) {
        if (results == null || !results.isArray()) return Collections.emptyList();
        try {
            return mapper.treeToValue(results, mapper.getTypeFactory().constructCollectionType(List.class, ArticleV2.class));
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new NewsdataException("could not decode the articles: " + e.getMessage(), e);
        }
    }

    /**
     * Decode {@code results} as a map — the shape the v1 count endpoints
     * return without an {@code interval}. Returns {@code null} when
     * {@code results} is not an object, as on every v2 count response; read
     * those through {@link #totalResults()} and {@link #results()}.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> aggregate(ObjectMapper mapper) {
        if (results == null || !results.isObject()) return null;
        try {
            return mapper.treeToValue(results, Map.class);
        } catch (Exception e) {
            return null;
        }
    }
}
