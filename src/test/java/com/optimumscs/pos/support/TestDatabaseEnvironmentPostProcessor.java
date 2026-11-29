package com.optimumscs.pos.support;

import org.springframework.boot.SpringApplication;
import com.optimumscs.pos.support.tenancy.SuiteCustomer;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;

import java.util.Locale;
import java.util.Map;

/**
 * Keeps the test suite off real data. The tests wipe orders, shifts and accounts, so they always
 * run against their own database: TEST_DATASOURCE_URL when set, otherwise PosTest on the local
 * server. Username and password still come from SPRING_DATASOURCE_USERNAME/PASSWORD (.env).
 *
 * <p>Registered in src/test/resources/META-INF/spring.factories, so it exists only on the test
 * classpath, and its property source goes first: it wins over SPRING_DATASOURCE_URL from .env,
 * which as an environment variable would otherwise beat any test config file. A URL whose
 * database name doesn't contain "test" is refused before anything connects.
 *
 * <p>Cleanup slice: the suite database is a registered customer ({@link SuiteCustomer}); its settings go just ahead of
 * application.yaml, so the environment, a test's own properties and a fixture's platform database or customers win. The app no longer reads spring.datasource.*; the tests' own
 * fixtures still do, so it is set here from the same values.
 */
public class TestDatabaseEnvironmentPostProcessor implements EnvironmentPostProcessor {
    static final String DEFAULT_URL =
            "jdbc:sqlserver://localhost:1433;databaseName=PosTest;encrypt=false;trustServerCertificate=true";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        var url = environment.getProperty("TEST_DATASOURCE_URL", DEFAULT_URL);
        var database = databaseName(url);
        if (database == null || !database.toLowerCase(Locale.ROOT).contains("test")) {
            throw new IllegalStateException("Refusing to run tests against database '" + database
                    + "': the tests delete data. Point TEST_DATASOURCE_URL at a database whose name contains 'test'.");
        }
        environment.getPropertySources().addFirst(new MapPropertySource("testDatabase", Map.of("spring.datasource.url", url,
                "spring.datasource.username", "${SPRING_DATASOURCE_USERNAME}",
                "spring.datasource.password", "${SPRING_DATASOURCE_PASSWORD}")));
        // Just ahead of application.yaml (which defaults the platform settings to empty), behind everything else.
        var sources = environment.getPropertySources();
        var config = sources.stream().map(PropertySource::getName).filter(name -> name.startsWith("Config resource")).findFirst();
        if (config.isPresent()) {
            sources.addBefore(config.get(), SuiteCustomer.propertySource(environment));
        } else {
            sources.addLast(SuiteCustomer.propertySource(environment));
        }
    }

    private static String databaseName(String url) {
        for (var part : url.split(";")) {
            var pair = part.split("=", 2);
            if (pair.length == 2 && pair[0].trim().equalsIgnoreCase("databaseName")) {
                return pair[1].trim();
            }
        }
        return null;
    }
}
