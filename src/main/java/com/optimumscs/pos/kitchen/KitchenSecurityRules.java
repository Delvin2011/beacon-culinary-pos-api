package com.optimumscs.pos.kitchen;

import com.optimumscs.pos.common.SecurityRules;
import com.optimumscs.pos.users.Role;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;
import org.springframework.stereotype.Component;

@Component
public class KitchenSecurityRules implements SecurityRules {
    @Override
    public void configure(AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry registry) {
        // The Head Chef has the same kitchen-display rights as KITCHEN.
        registry.requestMatchers("/kitchen/**").hasAnyRole(Role.KITCHEN.name(), Role.HEAD_CHEF.name(), Role.ADMIN.name());
    }
}
