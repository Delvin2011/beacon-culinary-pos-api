package com.optimumscs.pos.portal;

import com.optimumscs.pos.common.ErrorDto;
import com.optimumscs.pos.portal.RecentSignIn.RecentSignInRequiredException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/** T3-1: the portal API's error answers (this package's controllers only). */
@RestControllerAdvice(basePackageClasses = PortalErrors.class)
public class PortalErrors {

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorDto> invalid(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(new ErrorDto(e.getMessage(), "INVALID_PAGE"));
    }

    @ExceptionHandler(RecentSignInRequiredException.class)
    public ResponseEntity<ErrorDto> recentSignIn(RecentSignInRequiredException e) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new ErrorDto("Sign in again to do this.",
                RecentSignIn.CODE, Map.of("signInUrl", e.signInUrl())));
    }
}
