package com.optimumscs.pos.portal;

import org.springframework.http.HttpStatus;

/**
 * T3-2: a portal request refused, answered by {@link PortalErrors} with this status, a fixed code (the frontend's key)
 * and a message for the operator. Never holds a secret.
 */
public class PortalRefusal extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    public PortalRefusal(HttpStatus status, String code, String message) {
        super(message);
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
