package com.optimumscs.pos.portal;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * T3 follow-up: where an operator goes back to after a fresh sign-in (RECENT_SIGN_IN_REQUIRED's signInUrl carries it as
 * {@value #PARAMETER}). Only a relative path of the portal's own pages is accepted: it starts with /portal/ and holds
 * nothing but letters, digits, hyphens, underscores and single slashes, so no scheme, host, //, backslash, dot segment,
 * encoded character or query. Anything else lands on the customer list ({@value #FALLBACK}).
 */
final class PortalReturnPath {
    static final String PARAMETER = "returnTo";
    /** The frontend's customer list. */
    static final String FALLBACK = "/portal";
    /** The session attribute that holds it between the sign-in's start and its end. */
    static final String SESSION_ATTRIBUTE = PortalReturnPath.class.getName();

    private static final int MAX_LENGTH = 200;
    private static final Pattern PATH = Pattern.compile("/portal(?:/[A-Za-z0-9_-]+)+");

    private PortalReturnPath() {
    }

    /** The path when it is one the portal may return to. */
    static Optional<String> accept(String path) {
        if (path == null || path.length() > MAX_LENGTH || !PATH.matcher(path).matches()) {
            return Optional.empty();
        }
        return Optional.of(path);
    }

    /** The page a request came from (its Referer), when that is one of the portal's own pages at its own address. */
    static Optional<String> fromReferer(String referer, String baseUrl) {
        if (referer == null || baseUrl == null || !referer.startsWith(baseUrl + "/")) {
            return Optional.empty();
        }
        var path = referer.substring(baseUrl.length());
        var end = path.length();
        for (var mark : new char[]{'?', '#'}) {
            var at = path.indexOf(mark);
            if (at >= 0 && at < end) {
                end = at;
            }
        }
        return accept(path.substring(0, end));
    }
}
