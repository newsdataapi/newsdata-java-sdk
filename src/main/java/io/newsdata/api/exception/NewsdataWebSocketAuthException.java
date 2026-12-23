package io.newsdata.api.exception;

/**
 * The server rejected the WebSocket connection — bad API key, missing
 * WebSocket entitlement (or market access, for a market registration),
 * unknown {@code registration_id}, device limit reached, or exhausted quota.
 * Never retried, regardless of the {@code reconnect} setting.
 */
public class NewsdataWebSocketAuthException extends NewsdataWebSocketException {
    private static final long serialVersionUID = 1L;

    public NewsdataWebSocketAuthException(String message) {
        super(message);
    }

    public NewsdataWebSocketAuthException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * @param message      the server's explanation, or the close reason
     * @param cause        the underlying failure, or {@code null}
     * @param responseBody the raw error response the server sent, or {@code null}
     * @param errorCode    the server's error code, or {@code null}
     */
    public NewsdataWebSocketAuthException(String message, Throwable cause, String responseBody,
                                          String errorCode) {
        super(message, cause, responseBody, errorCode);
    }
}
