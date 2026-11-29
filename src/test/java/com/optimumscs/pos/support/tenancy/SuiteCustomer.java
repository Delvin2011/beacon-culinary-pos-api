package com.optimumscs.pos.support.tenancy;

import com.optimumscs.pos.support.baseline.ThrowawayDatabase;
import com.optimumscs.pos.tenancy.PlatformDatabase;
import com.optimumscs.pos.tenancy.context.CurrentCustomer;
import com.optimumscs.pos.tenancy.context.CustomerContext;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.commons.support.AnnotationSupport;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcBuilderCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Cleanup slice, TESTS ONLY: the suite's own database (PosTest, or TEST_DATASOURCE_URL) as a registered customer, so
 * every test runs as the app does since single-customer mode was removed: one customer, {@value #SLUG}, at host
 * {@value #HOST} (MockMvc's and TestRestTemplate's default address), in a throwaway platform database made once per
 * suite database and dropped when the JVM ends. The suite database keeps its full migration history and the demo data
 * the tests rely on. It is migrated here, as Spring Boot's start-up Flyway did before, with db/migration and
 * db/baseline (which only an empty database gets), so a test that points TEST_DATASOURCE_URL at a database built from
 * the baseline is served that database.
 *
 * <ul>
 *   <li>{@link #propertySource}: the settings, added just ahead of application.yaml in every test context's
 *       environment ({@code TestDatabaseEnvironmentPostProcessor}), so a test's own properties and a fixture with its
 *       own platform database (alpha and bravo: {@link MultiCustomerFixture}) always win. Made on first read. The
 *       platform hosts and the secrets apply only where the platform database is the suite customer's.</li>
 *   <li>{@link MockMvcHost}: MockMvc requests in such a context default to Host {@value #HOST}.</li>
 *   <li>{@link Extension} (JUnit's extension autodetection): each {@code @SpringBootTest} test in such a context, and
 *       outside the cross-customer suite, runs as this customer from before its transaction opens until after it
 *       ends, so the tests' own database calls go to the suite database. Requests set their own customer.</li>
 * </ul>
 */
public final class SuiteCustomer {
    public static final String SLUG = "test";
    public static final String HOST = "localhost";
    /** Its name in the customer directory: what reports and branding show while its receipt settings have none. */
    public static final String NAME = "Test Customer";
    private static final String PLATFORM_URL = "app.tenancy.platform.url";
    private static final List<String> PLATFORM_KEYS = List.of(PLATFORM_URL, "app.tenancy.platform.username",
            "app.tenancy.platform.password");
    private static final List<String> SERVED_KEYS = List.of("app.tenancy.platform-hosts", "SECRET_TEST_DB_LOGIN",
            "SECRET_TEST_DB_PASSWORD");
    private static final Pattern SERVER = Pattern.compile("^jdbc:sqlserver://([A-Za-z0-9.-]+)(?::(\\d+))?(;.*)?$");
    /** By the suite database's URL. */
    private static final Map<String, SuiteCustomer> BY_URL = new ConcurrentHashMap<>();

    private final ThrowawayDatabase platform;
    private final CurrentCustomer customer;
    private final Map<String, Object> settings;

    private SuiteCustomer(String url, String username, String password) throws SQLException {
        var server = SERVER.matcher(url);
        if (!server.matches()) {
            throw new IllegalStateException("The test database URL names no plain host and port");
        }
        Flyway.configure().dataSource(url, username, password)
                .locations("classpath:db/migration", "classpath:db/baseline")
                .cleanDisabled(true).baselineOnMigrate(false).load().migrate();
        // Registered with the collation it has, so the suite keeps the behaviour it has always had on its database.
        var collation = new JdbcTemplate(new DriverManagerDataSource(url, username, password)).queryForObject(
                "SELECT CONVERT(nvarchar(128), DATABASEPROPERTYEX(DB_NAME(), 'Collation'))", String.class);
        platform = ThrowawayDatabase.create(url, username, password, "SuitePlatform", "SQL_Latin1_General_CP1_CI_AS");
        try {
            platform.flyway(PlatformDatabase.LOCATION).migrate();
            var jdbc = new JdbcTemplate(
                    new DriverManagerDataSource(platform.url(), platform.username(), platform.password()));
            var id = jdbc.queryForObject("INSERT INTO tenants (slug, display_name, status) OUTPUT INSERTED.id "
                    + "VALUES (?, ?, 'ACTIVE')", Long.class, SLUG, NAME);
            jdbc.update("INSERT INTO tenant_hosts (tenant_id, host, is_primary) VALUES (?, ?, 1)", id, HOST);
            jdbc.update("INSERT INTO tenant_databases (tenant_id, server_host, server_port, database_name, "
                            + "connection_options, login_secret_name, password_secret_name, built_from_baseline, "
                            + "expected_collation) VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?)",
                    id, server.group(1), server.group(2) == null ? 1433 : Integer.parseInt(server.group(2)),
                    databaseName(url), options(server.group(3)), SLUG + "-db-login", SLUG + "-db-password", collation);
            customer = new CurrentCustomer(id, SLUG);
        } catch (RuntimeException e) {
            platform.close();
            throw e;
        }
        settings = Map.of(PLATFORM_KEYS.get(0), platform.url(), PLATFORM_KEYS.get(1), platform.username(),
                PLATFORM_KEYS.get(2), platform.password(),
                // The backend's own address is 127.0.0.1 only, so localhost is the customer's.
                SERVED_KEYS.get(0), "127.0.0.1", SERVED_KEYS.get(1), username, SERVED_KEYS.get(2), password);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                platform.close();
            } catch (SQLException ignored) {
                // best effort at JVM exit
            }
        }, "suite-customer-drop"));
    }

    private static SuiteCustomer get(Environment environment) {
        return BY_URL.computeIfAbsent(environment.getRequiredProperty("spring.datasource.url"), url -> {
            try {
                return new SuiteCustomer(url, environment.getRequiredProperty("spring.datasource.username"),
                        environment.getRequiredProperty("spring.datasource.password"));
            } catch (SQLException e) {
                throw new IllegalStateException("Couldn't register the suite database as a customer", e);
            }
        });
    }

    /** The suite customer whose platform database this environment uses, if any. */
    private static SuiteCustomer servedBy(Environment environment) {
        var platformUrl = environment.getProperty(PLATFORM_URL);
        return BY_URL.values().stream().filter(suite -> suite.platform.url().equals(platformUrl)).findFirst()
                .orElse(null);
    }

    /** The suite customer's settings for a test context (see the class comment). */
    public static EnumerablePropertySource<Object> propertySource(ConfigurableEnvironment environment) {
        return new EnumerablePropertySource<>("suite-customer", new Object()) {
            @Override
            public String[] getPropertyNames() {
                var names = new ArrayList<>(PLATFORM_KEYS);
                names.addAll(SERVED_KEYS);
                return names.toArray(String[]::new);
            }

            @Override
            public Object getProperty(String name) {
                if (PLATFORM_KEYS.contains(name)) {
                    return get(environment).settings.get(name);
                }
                if (SERVED_KEYS.contains(name)) {
                    var suite = servedBy(environment);
                    return suite == null ? null : suite.settings.get(name);
                }
                return null;
            }
        };
    }

    /**
     * MockMvc sends no Host header unless a test sets one: in a context on the suite customer's platform database,
     * every request defaults to {@value #HOST}, as a browser at that address sends it. A test's own Host header wins.
     * Registered for {@code @AutoConfigureMockMvc} (META-INF/spring/...AutoConfigureMockMvc.imports).
     */
    @AutoConfiguration
    public static class MockMvcHost {
        @Bean
        MockMvcBuilderCustomizer suiteCustomerHost(Environment environment) {
            return builder -> {
                if (servedBy(environment) != null) {
                    builder.defaultRequest(MockMvcRequestBuilders.get("/").header(HttpHeaders.HOST, HOST));
                }
            };
        }
    }

    /** Runs each Spring Boot test as the suite customer (see the class comment). */
    public static class Extension implements BeforeEachCallback, AfterEachCallback {
        private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace.create(SuiteCustomer.class);

        @Override
        public void beforeEach(ExtensionContext context) {
            var testClass = context.getRequiredTestClass();
            if (MultiCustomerIntegrationTest.class.isAssignableFrom(testClass)
                    || context.getTags().contains(MultiCustomerIntegrationTest.TAG)
                    || !AnnotationSupport.isAnnotated(testClass, SpringBootTest.class)) {
                return;
            }
            var suite = servedBy(SpringExtension.getApplicationContext(context).getEnvironment());
            if (suite != null) {
                context.getStore(NAMESPACE).put(CustomerContext.Scope.class, CustomerContext.open(suite.customer));
            }
        }

        @Override
        public void afterEach(ExtensionContext context) {
            var scope = context.getStore(NAMESPACE).remove(CustomerContext.Scope.class, CustomerContext.Scope.class);
            if (scope != null) {
                scope.close();
            }
        }
    }

    private static String databaseName(String url) {
        for (var part : url.split(";")) {
            var pair = part.split("=", 2);
            if (pair.length == 2 && pair[0].trim().equalsIgnoreCase("databaseName")) {
                return pair[1].trim();
            }
        }
        throw new IllegalStateException("The test database URL names no database");
    }

    private static String options(String rest) {
        if (rest == null) {
            return null;
        }
        var kept = new ArrayList<String>();
        for (var part : rest.split(";")) {
            if (!part.isBlank() && !part.toLowerCase().startsWith("databasename=")) {
                kept.add(part.trim());
            }
        }
        return kept.isEmpty() ? null : String.join(";", kept);
    }
}
