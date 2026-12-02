package com.optimumscs.pos.portal;

import com.optimumscs.pos.common.logging.RequestContextFilter;
import com.optimumscs.pos.tenancy.secrets.SecretResolver;
import com.optimumscs.pos.tenancy.web.CustomerResolutionFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.client.oidc.web.logout.OidcClientInitiatedLogoutSuccessHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.time.Clock;
import java.util.List;
import java.util.Map;

/**
 * T3-1: the vendor portal's sign-in (docs/2026-11-30-operator-sign-in.md), only while app.portal.enabled. A security
 * chain of its own, ahead of the customer chain, for the requests CustomerResolutionFilter marked as the portal's
 * address: OpenID Connect with Microsoft Entra ID (authorization code with PKCE, the backend a confidential client,
 * one tenant), a server-side session (POS_PORTAL), CSRF on writes, the Operator app role for everything but the
 * sign-in endpoints, and sign-out at Entra too. This chain never reads a customer token.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.portal.enabled", havingValue = "true")
@EnableConfigurationProperties(PortalProperties.class)
public class PortalSecurityConfig {
    static final String REGISTRATION = "entra";
    static final String AUTHORIZATION_BASE = "/portal/oauth2/authorization";
    static final String CALLBACK = "/portal/login/oauth2/code/";
    /** The frontend's pages at the portal's address (not the API): where a refused sign-in and a sign-out land. */
    static final String NOT_AUTHORISED_PAGE = "/portal/not-authorised";
    static final String SIGN_IN_PAGE = "/portal/sign-in";
    static final String LOGOUT = "/portal/logout";

    /** Built here, not from spring.security.oauth2.* properties: no metadata fetch at start-up, the secret from SecretResolver. */
    @Bean
    ClientRegistrationRepository portalClientRegistrations(PortalProperties portal, SecretResolver secrets,
                                                           @Value("${cookie.path-prefix:}") String pathPrefix) {
        var problems = portal.problems();
        if (!problems.isEmpty()) {
            throw new IllegalStateException("The portal settings are incomplete: " + String.join("; ", problems));
        }
        var entra = portal.getEntra().base();
        return new InMemoryClientRegistrationRepository(ClientRegistration.withRegistrationId(REGISTRATION)
                .clientName("Microsoft Entra ID")
                .clientId(portal.getEntra().getClientId())
                .clientSecret(secrets.resolve(PortalProperties.CLIENT_SECRET_NAME))
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_POST)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(portal.getBaseUrl() + pathPrefix + CALLBACK + REGISTRATION)
                .scope("openid", "profile", "email")
                .authorizationUri(entra + "/oauth2/v2.0/authorize")
                .tokenUri(entra + "/oauth2/v2.0/token")
                .jwkSetUri(entra + "/discovery/v2.0/keys")
                // The ID token's iss must be exactly this: tokens from any other tenant are refused.
                .issuerUri(entra + "/v2.0")
                .userNameAttributeName("oid")
                .providerConfigurationMetadata(Map.of("end_session_endpoint", entra + "/oauth2/v2.0/logout"))
                .build());
    }

    @Bean
    @Order(1)
    SecurityFilterChain portalChain(HttpSecurity http, PortalProperties portal, ClientRegistrationRepository registrations,
                                    PortalOperators operators, Clock clock) throws Exception {
        // XSRF-TOKEN: host-only, Secure, readable by the portal's pages (Path=/, as Spring's standard repository), sent
        // back as X-XSRF-TOKEN or a form's _csrf field on every write.
        var csrfTokens = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrfTokens.setCookiePath("/");
        csrfTokens.setCookieCustomizer(cookie -> cookie.secure(true).sameSite("Lax"));
        var signOut = new OidcClientInitiatedLogoutSuccessHandler(registrations);
        // Back to the portal's sign-in page; Entra returns only to a registered address (the doc, section 3).
        signOut.setPostLogoutRedirectUri(portal.getBaseUrl() + SIGN_IN_PAGE);
        signOut.setDefaultTargetUrl(portal.getBaseUrl() + SIGN_IN_PAGE);

        http.securityMatcher(request -> Boolean.TRUE.equals(request.getAttribute(CustomerResolutionFilter.PORTAL_ATTRIBUTE)))
            .cors(c -> c.configurationSource(portalCors(portal.getBaseUrl())))
            // Spring Security 6.4's single-page-app setup: the plain handler, so the cookie's value is the header's.
            .csrf(c -> c.csrfTokenRepository(csrfTokens).csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()))
            // An anonymous probe makes no session.
            .requestCache(c -> c.requestCache(new NullRequestCache()))
            .authorizeHttpRequests(c -> c
                    .requestMatchers(AUTHORIZATION_BASE + "/**", CALLBACK + "*").permitAll()
                    .anyRequest().hasRole(PortalOperators.ROLE))
            .oauth2Login(c -> c
                    .loginPage(AUTHORIZATION_BASE + "/" + REGISTRATION)
                    .authorizationEndpoint(a -> a.baseUri(AUTHORIZATION_BASE).authorizationRequestResolver(resolver(registrations)))
                    .redirectionEndpoint(r -> r.baseUri(CALLBACK + "*"))
                    .userInfoEndpoint(u -> u.oidcUserService(operators))
                    .successHandler((request, response, authentication) -> {
                        operators.signedIn(request, authentication);
                        response.sendRedirect(portal.getBaseUrl() + afterSignIn(request));
                    })
                    .failureHandler((request, response, exception) -> {
                        operators.signInFailed(exception);
                        response.sendRedirect(portal.getBaseUrl() + NOT_AUTHORISED_PAGE);
                    }))
            // POST, CSRF-protected; the session ends here, then Entra's own sign-out.
            .logout(c -> c.logoutUrl(LOGOUT)
                    .addLogoutHandler((request, response, authentication) -> operators.signedOut(authentication))
                    .logoutSuccessHandler(signOut))
            .addFilterAfter(new PortalSessionLimits(portal, clock), SecurityContextHolderFilter.class)
            .exceptionHandling(c -> {
                // An API: 401, never a redirect to the sign-in.
                c.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED));
                c.accessDeniedHandler((request, response, denied) -> response.setStatus(HttpStatus.FORBIDDEN.value()));
            });
        return http.build();
    }

    /**
     * PKCE on every sign-in (the backend is a confidential client too); ?fresh=true asks Entra for the credentials again.
     * T3 follow-up: a sign-in that starts with ?returnTo= keeps it in the session for {@link #afterSignIn}: the path
     * when the portal may return to it, else the customer list (a start without one leaves none).
     */
    private static OAuth2AuthorizationRequestResolver resolver(ClientRegistrationRepository registrations) {
        var plain = new DefaultOAuth2AuthorizationRequestResolver(registrations, AUTHORIZATION_BASE);
        plain.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
        var fresh = new DefaultOAuth2AuthorizationRequestResolver(registrations, AUTHORIZATION_BASE);
        fresh.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce()
                .andThen(builder -> builder.additionalParameters(parameters -> parameters.put("prompt", "login"))));
        return new OAuth2AuthorizationRequestResolver() {
            @Override
            public OAuth2AuthorizationRequest resolve(HttpServletRequest request) {
                return keepReturnPath(request, (request.getParameter("fresh") != null ? fresh : plain).resolve(request));
            }

            @Override
            public OAuth2AuthorizationRequest resolve(HttpServletRequest request, String registrationId) {
                return keepReturnPath(request,
                        (request.getParameter("fresh") != null ? fresh : plain).resolve(request, registrationId));
            }
        };
    }

    private static OAuth2AuthorizationRequest keepReturnPath(HttpServletRequest request, OAuth2AuthorizationRequest started) {
        if (started != null) {
            var asked = request.getParameter(PortalReturnPath.PARAMETER);
            if (asked == null) {
                var session = request.getSession(false);
                if (session != null) {
                    session.removeAttribute(PortalReturnPath.SESSION_ATTRIBUTE);
                }
            } else {
                request.getSession().setAttribute(PortalReturnPath.SESSION_ATTRIBUTE,
                        PortalReturnPath.accept(asked).orElse(PortalReturnPath.FALLBACK));
            }
        }
        return started;
    }

    /** Where a sign-in lands: the page the sign-in started with (checked again), the customer list, or / as before. */
    private static String afterSignIn(HttpServletRequest request) {
        var session = request.getSession(false);
        var kept = session == null ? null : session.getAttribute(PortalReturnPath.SESSION_ATTRIBUTE);
        if (kept == null) {
            return "/";
        }
        session.removeAttribute(PortalReturnPath.SESSION_ATTRIBUTE);
        return PortalReturnPath.accept(kept.toString()).orElse(PortalReturnPath.FALLBACK);
    }

    /** Only the portal's own origin: customer sites share the site (pos.localhost) and must not read portal answers. */
    private static CorsConfigurationSource portalCors(String origin) {
        var cors = new CorsConfiguration();
        cors.setAllowedOrigins(List.of(origin));
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        cors.setAllowedHeaders(List.of("*"));
        cors.setExposedHeaders(List.of(RequestContextFilter.HEADER));
        cors.setAllowCredentials(true);
        var source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cors);
        return source;
    }
}
