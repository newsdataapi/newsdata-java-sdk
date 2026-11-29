package io.newsdata.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.newsdata.api.exception.NewsdataException;

/**
 * Decoding v1 articles. On plans without the AI add-ons the API sends a plain
 * notice string in place of {@code ai_tag}, {@code ai_region}, {@code ai_org}
 * (normally lists) and {@code sentiment_stats} (normally an object); the model
 * must accept both shapes and never drop the page.
 */
class ArticleTest {

    private static final String NOTICE = "ONLY AVAILABLE IN PROFESSIONAL AND CORPORATE PLANS";

    private final ObjectMapper mapper = new ObjectMapper();

    private NewsdataResponse response(String resultsJson) throws Exception {
        return new NewsdataResponse("success", 1, mapper.readTree(resultsJson), null, null);
    }

    @Test
    void planGatedFieldsSentAsStringsStillDecodeEveryArticle() throws Exception {
        String gated = "{\"article_id\":\"%s\",\"title\":\"%s\","
                + "\"ai_tag\":\"" + NOTICE + "\",\"ai_region\":\"" + NOTICE + "\","
                + "\"ai_org\":\"" + NOTICE + "\",\"sentiment_stats\":\"" + NOTICE + "\"}";
        var resp = response("[" + String.format(gated, "a1", "one") + ","
                + String.format(gated, "a2", "two") + "]");

        List<Article> articles = resp.articles(mapper);

        assertEquals(2, articles.size(), "no article may be dropped");
        Article first = articles.get(0);
        assertEquals("one", first.title());
        // Same as ArticleV2: the notice becomes a one-element list.
        assertEquals(List.of(NOTICE), first.aiTag());
        assertTrue(ArticleV2.isPlanNotice(first.aiRegion().get(0)));
        assertEquals(List.of(NOTICE), first.aiOrg());
        assertNull(first.sentimentStats(), "a notice string is not sentiment statistics");
    }

    @Test
    void theNormalShapesStillDecode() throws Exception {
        var resp = response("[{\"article_id\":\"a1\",\"ai_tag\":[\"politics\",\"economy\"],"
                + "\"sentiment_stats\":{\"positive\":0.2,\"neutral\":0.7,\"negative\":0.1}}]");

        Article article = resp.articles(mapper).get(0);

        assertEquals(List.of("politics", "economy"), article.aiTag());
        Map<String, Object> stats = article.sentimentStats();
        assertEquals(0.7, ((Number) stats.get("neutral")).doubleValue());
    }

    @Test
    void otherListFieldsAcceptAPlainStringToo() throws Exception {
        var resp = response("[{\"article_id\":\"a1\",\"keywords\":\"election\","
                + "\"creator\":\"Jane Doe\",\"country\":\"india\",\"category\":\"politics\"}]");

        Article article = resp.articles(mapper).get(0);

        assertEquals(List.of("election"), article.keywords());
        assertEquals(List.of("Jane Doe"), article.creator());
        assertEquals(List.of("india"), article.country());
        assertEquals(List.of("politics"), article.category());
    }

    @Test
    void absentAndNullListFieldsStayNull() throws Exception {
        var resp = response("[{\"article_id\":\"a1\",\"keywords\":null}]");

        Article article = resp.articles(mapper).get(0);

        assertNull(article.keywords(), "explicit null");
        assertNull(article.aiTag(), "absent");
    }

    @Test
    void fetchedAtSummaryDuplicateAndCoinAreKept() throws Exception {
        var resp = response("[{\"article_id\":\"a1\",\"fetched_at\":\"2026-11-29 10:15:00\","
                + "\"ai_summary\":\"A short summary.\",\"duplicate\":true,\"coin\":[\"btc\",\"eth\"]}]");

        Article article = resp.articles(mapper).get(0);

        assertEquals("2026-11-29 10:15:00", article.fetchedAt());
        assertEquals("A short summary.", article.aiSummary());
        assertEquals(Boolean.TRUE, article.duplicate());
        assertEquals(List.of("btc", "eth"), article.coin());
    }

    @Test
    void theAddedFieldsFollowTheRulesOfTheOthers() throws Exception {
        var resp = response("[{\"article_id\":\"a1\"},"
                + "{\"article_id\":\"a2\",\"duplicate\":false,\"coin\":\"btc\"}]");

        List<Article> articles = resp.articles(mapper);

        Article absent = articles.get(0);
        assertNull(absent.fetchedAt());
        assertNull(absent.aiSummary());
        assertNull(absent.duplicate());
        assertNull(absent.coin(), "an absent list stays null");
        Article second = articles.get(1);
        assertEquals(Boolean.FALSE, second.duplicate());
        assertEquals(List.of("btc"), second.coin(), "a plain string becomes a one-element list");
    }

    @Test
    void theEarlierConstructorStillBuildsAnArticle() {
        Article article = new Article("a1", "title", null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null);

        assertEquals("a1", article.articleId());
        assertEquals("title", article.title());
        assertNull(article.fetchedAt());
        assertNull(article.aiSummary());
        assertNull(article.duplicate());
        assertNull(article.coin());
    }

    @Test
    void aDecodeFailureThrowsInsteadOfReturningAnEmptyList() throws Exception {
        var resp = response("[{\"article_id\":\"a1\",\"source_priority\":\"not a number\"}]");

        var err = assertThrows(NewsdataException.class, () -> resp.articles(mapper));
        assertTrue(err.getCause() != null, "the decode failure is kept as the cause");
    }

    @Test
    void aVersion2DecodeFailureThrowsToo() throws Exception {
        var resp = response("[{\"id\":\"a1\",\"media\":12345}]");

        assertThrows(NewsdataException.class, () -> resp.articlesV2(mapper));
    }
}
