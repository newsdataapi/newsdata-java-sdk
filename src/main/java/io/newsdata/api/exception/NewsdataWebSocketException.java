package io.newsdata.api.exception;

/**
 * A real-time WebSocket stream failure
 * (see {@code io.newsdata.api.NewsDataApiWebSocket}).
 *
 * <p>When the server explained the failure in an error response before
 * closing ({@code {"status":"error","results":{"message":...,"code":...}}}),
 * the message is the server's explanation, {@link #errorCode()} its code
 * (for example {@code Unauthorized} or {@code ServerError}) and
 * {@link #responseBody()} the raw response.
 */
public class NewsdataWebSocketException extends NewsdataException {
    private static final long serialVersionUID = 1L;

    private final String responseBody;
    private final String errorCode;

    public NewsdataWebSocketException(String message) {
        this(message, null, null, null);
    }

    public NewsdataWebSocketException(String message, Throwable cause) {
        this(message, cause, null, null);
    }

    /**
     * @param message      the server's explanation, or a description of the failure
     * @param cause        the underlying failure, or {@code null}
     * @param responseBody the raw error response the server sent, or {@code null}
     * @param errorCode    the server's error code, or {@code null}
     */
    public NewsdataWebSocketException(String message, Throwable cause, String responseBody,
                                      String errorCode) {
        super(message, cause);
        this.responseBody = responseBody;
        this.errorCode = errorCode;
    }

    /** The raw error response the server sent before closing, or {@code null} when none. */
    public String responseBody() {
        return responseBody;
    }

    /**
     * The server's error code ({@code Unauthorized}, {@code ApiLimitExceeded},
     * {@code DeviceLimitExceeded}, {@code ServerError}, ...), or {@code null}
     * when unknown.
     */
    public String errorCode() {
        return errorCode;
    }
}
