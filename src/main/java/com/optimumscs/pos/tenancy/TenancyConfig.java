package com.optimumscs.pos.tenancy;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.time.Clock;
import java.util.Arrays;
import java.util.LinkedHashSet;

/**
 * T1-1: tenancy settings and the platform database (the customer directory), which the app always has: every customer
 * is served at its own address (single-customer mode was removed on 2026-11-27).
 */
@Configuration
@EnableConfigurationProperties(TenancyProperties.class)
public class TenancyConfig {
    static final String PLATFORM_DATABASE_BEAN = "platformDatabase";

    @Bean(name = PLATFORM_DATABASE_BEAN)
    public PlatformDatabase platformDatabase(TenancyProperties properties) {
        return new PlatformDatabase(properties);
    }

    /** The customer directory, read from the platform database (snapshot for directory-cache-ttl). */
    @Bean
    public CustomerDirectory customerDirectory(PlatformDatabase platformDatabase, Clock clock, TenancyProperties properties) {
        return new CustomerDirectory(platformDatabase.jdbc(), clock, properties.getDirectoryCacheTtl());
    }

    /**
     * Every DataSource bean (the customer data source) depends on the platform database, so its
     * migrations run before anything touches a customer database (the customer Flyway, JPA, the jobs).
     */
    @Bean
    public static BeanFactoryPostProcessor dataSourcesAfterPlatformDatabase() {
        return beanFactory -> {
            for (var name : beanFactory.getBeanNamesForType(DataSource.class, true, false)) {
                var definition = beanFactory.getBeanDefinition(name);
                var dependsOn = new LinkedHashSet<String>();
                if (definition.getDependsOn() != null) {
                    dependsOn.addAll(Arrays.asList(definition.getDependsOn()));
                }
                dependsOn.add(PLATFORM_DATABASE_BEAN);
                definition.setDependsOn(dependsOn.toArray(String[]::new));
            }
        };
    }
}
