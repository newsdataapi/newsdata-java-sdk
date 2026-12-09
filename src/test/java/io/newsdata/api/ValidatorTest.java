package io.newsdata.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.newsdata.api.exception.NewsdataValidationException;

class ValidatorTest {

    private static Map<String, Object> m(String k1, Object v1) {
        var m = new HashMap<String, Object>();
        m.put(k1, v1);
        return m;
    }

    private static Map<String, Object> m(String k1, Object v1, String k2, Object v2) {
        var m = new HashMap<String, Object>();
        m.put(k1, v1);
        m.put(k2, v2);
        return m;
    }

    @Test
    void arraysAreCommaJoined() {
        var out = Validator.validateAndEncode("latest", m("country", List.of("us", "gb")));
        assertEquals("us,gb", out.get("country"));
    }

    @Test
    void booleansAreCoercedToFlag() {
        var out = Validator.validateAndEncode("latest",
                m("full_content", true, "image", false));
        assertEquals("1", out.get("full_content"));
        assertEquals("0", out.get("image"));
    }

    @Test
    void flagTakesBooleanNotCollection() {
        var out = Validator.validateAndEncode("news_v2", m("content", true));
        assertEquals("1", out.get("content"));
        var ex = assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("news_v2", m("content", List.of("1"))));
        assertEquals("content", ex.param());
    }

    @Test
    void sizeTakesIntegerNotDoubleOrCollection() {
        var out = Validator.validateAndEncode("latest", m("size", 10));
        assertEquals("10", out.get("size"));
        for (Object bad : List.of(10.0, 10.5, List.of("10"))) {
            var ex = assertThrows(NewsdataValidationException.class,
                    () -> Validator.validateAndEncode("latest", m("size", bad)));
            assertEquals("size", ex.param());
        }
    }

    @Test
    void sentimentScoreTakesNumberNotCollection() {
        var out = Validator.validateAndEncode("latest",
                m("sentiment", "positive", "sentiment_score", 1));
        assertEquals("1", out.get("sentiment_score"));
        var ex = assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("latest",
                        m("sentiment", "positive", "sentiment_score", List.of("0.5"))));
        assertEquals("sentiment_score", ex.param());
    }

    @Test
    void stringParamTakesNumberOrStringCollectionNotBoolean() {
        var out = Validator.validateAndEncode("latest", m("q", 2024, "country", List.of("us")));
        assertEquals("2024", out.get("q"));
        assertEquals("us", out.get("country"));
        var ex = assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("latest", m("q", true)));
        assertEquals("q", ex.param());
    }

    @Test
    void keysAreLowercased() {
        var out = Validator.validateAndEncode("latest", m("qInTitle", "hi"));
        assertEquals("hi", out.get("qintitle"));
    }

    @Test
    void nullValuesAreDropped() {
        var out = Validator.validateAndEncode("latest", m("q", "x", "country", null));
        assertEquals("x", out.get("q"));
        assertFalse(out.containsKey("country"));
    }

    @Test
    void sizeUpperBoundRejected() {
        var ex = assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("latest", m("size", Constants.SIZE_MAX + 1)));
        assertEquals("size", ex.param());
    }

    @Test
    void sizeLongOutsideIntRangeIsAValidationError() {
        assertEquals("10", Validator.validateAndEncode("latest", m("size", 10L)).get("size"));
        for (long bad : new long[] {3_000_000_000L, Long.MIN_VALUE}) {
            var ex = assertThrows(NewsdataValidationException.class,
                    () -> Validator.validateAndEncode("latest", m("size", bad)));
            assertEquals("size", ex.param());
            assertEquals("size must be between 1 and 50 (got " + bad + ")", ex.getMessage());
        }
    }

    @Test
    void sizeStringOutsideIntRangeGetsTheBoundsError() {
        for (String bad : List.of("3000000000", "99999999999999999999", "-5")) {
            var ex = assertThrows(NewsdataValidationException.class,
                    () -> Validator.validateAndEncode("latest", m("size", bad)));
            assertEquals("size", ex.param());
            assertEquals("size must be between 1 and 50 (got " + bad + ")", ex.getMessage());
        }
        var ex = assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("latest", m("size", "ten")));
        assertEquals("size must be an integer", ex.getMessage());
        assertEquals("10", Validator.validateAndEncode("latest", m("size", "+10")).get("size"));
    }

    @Test
    void sentimentScoreStringMustBeAPlainDecimal() {
        for (String bad : List.of("", "  ", "0x1p0", "1.5f", "1d", "1,5", "1e400")) {
            var ex = assertThrows(NewsdataValidationException.class,
                    () -> Validator.validateAndEncode("latest",
                            m("sentiment", "positive", "sentiment_score", bad)),
                    bad);
            assertEquals("sentiment_score", ex.param());
        }
        String[][] accepted = {{" 0.5 ", "0.5"}, {".5", ".5"}, {"-1", "-1"}, {"5e-1", "5e-1"}};
        for (String[] ok : accepted) {
            var out = Validator.validateAndEncode("latest",
                    m("sentiment", "positive", "sentiment_score", ok[0]));
            assertEquals(ok[1], out.get("sentiment_score"), ok[0]);
        }
    }

    @Test
    void sentimentScoreMustBeFinite() {
        for (Object bad : List.of(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                Float.NaN, "NaN", "Infinity", "-Infinity", "Inf")) {
            var ex = assertThrows(NewsdataValidationException.class,
                    () -> Validator.validateAndEncode("latest",
                            m("sentiment", "positive", "sentiment_score", bad)),
                    String.valueOf(bad));
            assertEquals("sentiment_score", ex.param());
        }
        var out = Validator.validateAndEncode("latest",
                m("sentiment", "positive", "sentiment_score", "0.25"));
        assertEquals("0.25", out.get("sentiment_score"));
    }

    @Test
    void typeErrorsNameWhatIsAccepted() {
        var ex = assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("latest", m("q", true)));
        assertEquals("q must be a String, a Number, a Collection or an array", ex.getMessage());

        var arrays = Validator.validateAndEncode("latest", m("country", new String[] {"us", "gb"}));
        assertEquals("us,gb", arrays.get("country"));

        ex = assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("latest", m("q", List.of("a", true))));
        assertEquals("all items in q must be strings or numbers", ex.getMessage());
        assertEquals("q,7", Validator.validateAndEncode("latest", m("q", List.of("q", 7))).get("q"));
    }

    @Test
    void sizeWithinBoundsAccepted() {
        var out = Validator.validateAndEncode("latest", m("size", 50));
        assertEquals("50", out.get("size"));
    }

    @Test
    void mutuallyExclusiveParamsRejected() {
        assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("latest", m("q", "a", "qInTitle", "b")));
    }

    @Test
    void unknownParameterRejected() {
        var ex = assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("latest", m("nope", "x")));
        assertEquals("nope", ex.param());
    }

    @Test
    void cryptoRejectsCountry() {
        assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("crypto", m("country", "us")));
    }

    @Test
    void sentimentScoreRequiresSentiment() {
        var ex = assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("latest", m("sentiment_score", 0.5)));
        assertEquals("sentiment_score", ex.param());
    }

    @Test
    void sentimentScoreWithSentimentAccepted() {
        var out = Validator.validateAndEncode("latest",
                m("sentiment", "positive", "sentiment_score", 0.5));
        assertEquals("positive", out.get("sentiment"));
        assertEquals("0.5", out.get("sentiment_score"));
    }

    @Test
    void countRequiresDateRange() {
        assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("count", m("q", "x")));
    }

    @Test
    void countWithDatesAccepted() {
        var out = Validator.validateAndEncode("count",
                m("from_date", "2024-01-01", "to_date", "2024-01-02"));
        assertEquals("2024-01-01", out.get("from_date"));
        assertEquals("2024-01-02", out.get("to_date"));
    }

    @Test
    void countRawQueryMustCarryBothDates() {
        var noTo = assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("count", m("rawQuery", "q=x&from_date=2024-01-01")));
        assertEquals("to_date", noTo.param());
        var noFrom = assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("crypto_count", m("rawQuery", "coin=btc")));
        assertEquals("from_date", noFrom.param());
    }

    @Test
    void countRawQueryWithBothDatesAccepted() {
        var out = Validator.validateAndEncode("market_count",
                m("rawQuery", "q=x&from_date=2024-01-01&to_date=2024-01-02"));
        assertEquals("2024-01-01", out.get("from_date"));
        assertEquals("2024-01-02", out.get("to_date"));
        assertEquals("x", out.get("q"));
    }

    @Test
    void rawQueryParsedAndValidated() {
        var out = Validator.validateAndEncode("latest", m("rawQuery", "q=foo&country=us"));
        assertEquals("foo", out.get("q"));
        assertEquals("us", out.get("country"));
    }

    @Test
    void rawQueryRejectsOtherParams() {
        assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("latest",
                        m("rawQuery", "q=foo", "country", "us")));
    }

    @Test
    void rawQueryRejectsUnknownKey() {
        assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("latest", m("rawQuery", "bogus=1")));
    }

    @Test
    void rawQueryIgnoresEmbeddedApiKey() {
        var out = Validator.validateAndEncode("latest", m("rawQuery", "apikey=secret&q=foo"));
        assertEquals("foo", out.get("q"));
        assertFalse(out.containsKey("apikey"));
    }

    @Test
    void rawQueryAcceptsFullUrl() {
        var out = Validator.validateAndEncode("latest",
                m("rawQuery", "https://newsdata.io/api/1/latest?q=foo&language=en"));
        assertEquals("foo", out.get("q"));
        assertEquals("en", out.get("language"));
    }

    @Test
    void validationErrorExposesParamName() {
        var ex = assertThrows(NewsdataValidationException.class,
                () -> Validator.validateAndEncode("latest", m("size", 999)));
        assertEquals("size", ex.param());
    }
}
