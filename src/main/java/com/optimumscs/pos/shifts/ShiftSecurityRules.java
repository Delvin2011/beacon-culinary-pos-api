package com.optimumscs.pos.shifts;

import com.optimumscs.pos.common.SecurityRules;
import com.optimumscs.pos.users.Role;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;
import org.springframework.stereotype.Component;

@Component
public class ShiftSecurityRules implements SecurityRules {
    @Override
    public void configure(AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry registry) {
        registry.requestMatchers("/shifts/**").hasAnyRole(Role.CASHIER.name(), Role.ADMIN.name());
    }
}
