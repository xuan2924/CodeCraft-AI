package ai.codecraft.common;

import org.springframework.http.HttpStatus;

public enum ErrorCode {
    BAD_REQUEST(HttpStatus.BAD_REQUEST, "BAD_REQUEST"),
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "FORBIDDEN"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "NOT_FOUND"),
    CONFLICT(HttpStatus.CONFLICT, "CONFLICT"),
    REVISION_CONFLICT(HttpStatus.CONFLICT, "REVISION_CONFLICT"),
    STALE_CONTROL(HttpStatus.CONFLICT, "STALE_CONTROL"),
    CONTROL_HELD(HttpStatus.CONFLICT, "CONTROL_HELD"),
    PAYLOAD_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE"),
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED"),
    SSRF_BLOCKED(HttpStatus.BAD_REQUEST, "SSRF_BLOCKED"),
    MODEL_UNAVAILABLE(HttpStatus.BAD_GATEWAY, "MODEL_UNAVAILABLE"),
    MODEL_OUTPUT_LIMIT(HttpStatus.BAD_GATEWAY, "MODEL_OUTPUT_LIMIT"),
    SANDBOX_ERROR(HttpStatus.BAD_GATEWAY, "SANDBOX_ERROR"),
    SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");

    private final HttpStatus status;
    private final String code;

    ErrorCode(HttpStatus status, String code) {
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }
}
