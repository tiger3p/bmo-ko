package io.github.tiger3p.bmo;

/**
 * Runtime exception raised when the native BMO-ko engine reports an error status.
 */
public final class BmoException extends RuntimeException {
    private final int statusCode;

    /**
     * Creates a new exception with a native status code and message.
     *
     * @param statusCode native negative status code
     * @param message    detail message
     */
    public BmoException(int statusCode, String message) {
        super(statusName(statusCode) + (message != null && !message.isEmpty() ? ": " + message : ""));
        this.statusCode = statusCode;
    }

    /**
     * Returns the native status code.
     *
     * @return native status code
     */
    public int statusCode() {
        return statusCode;
    }

    static String statusName(int code) {
        switch (code) {
            case 0: return "BMO_OK";
            case -1: return "BMO_ERR_INVALID_ARG";
            case -2: return "BMO_ERR_OUT_OF_MEMORY";
            case -3: return "BMO_ERR_INVALID_MAGIC";
            case -4: return "BMO_ERR_UNSUPPORTED_VERSION";
            case -5: return "BMO_ERR_TRUNCATED_DATA";
            case -6: return "BMO_ERR_UNALIGNED_BUFFER";
            case -7: return "BMO_ERR_INVALID_FORMAT";
            case -8: return "BMO_ERR_INVALID_USER_DICT";
            case -9: return "BMO_ERR_INPUT_TOO_LARGE";
            case -10: return "BMO_ERR_INTERNAL";
            default: return "BMO_ERR_UNKNOWN(" + code + ")";
        }
    }
}
