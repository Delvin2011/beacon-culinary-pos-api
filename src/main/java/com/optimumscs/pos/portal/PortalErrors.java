package com.optimumscs.pos.portal;

import com.optimumscs.pos.common.ErrorDto;
import com.optimumscs.pos.portal.RecentSignIn.RecentSignInRequiredException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/** T3-1: the portal API's error answers (this package's controllers only; T3-2: and portal.customers'). */
@RestControllerAdvice(basePackageClasses = PortalErrors.class)
public class PortalErrors {

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorDto> invalid(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(new ErrorDto(e.getMessage(), "INVALID_PAGE"));
    }

    /** T3-2: a refused request: its status, a fixed code and a message for the operator (never a secret). */
    @ExceptionHandler(PortalRefusal.class)
    public ResponseEntity<ErrorDto> refused(PortalRefusal e) {
        return ResponseEntity.status(e.status()).body(new ErrorDto(e.getMessage(), e.code()));
    }

    @ExceptionHandler(RecentSignInRequiredException.class)
    public ResponseEntity<ErrorDto> recentSignIn(RecentSignInRequiredException e) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new ErrorDto("Sign in again to do this.",
                RecentSignIn.CODE, Map.of("signInUrl", e.signInUrl())));
    }
}
