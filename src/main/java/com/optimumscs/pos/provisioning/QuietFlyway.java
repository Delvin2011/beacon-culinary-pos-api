package com.optimumscs.pos.provisioning;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.api.logging.Log;
import org.flywaydb.core.api.logging.LogCreator;

/**
 * Flyway as every operator tool runs it (T0-7, T1-1, T1-4; moved here by T3-2 so the provisioning worker shares it):
 * no baseline-on-migrate, clean disabled, and Flyway's own logging off, since its messages include the full database URL.
 */
public final class QuietFlyway {
    private QuietFlyway() {
    }

    public static FluentConfiguration configure(String url, String username, String password, String... locations) {
        return Flyway.configure().dataSource(url, username, password).locations(locations).cleanDisabled(true)
                .baselineOnMigrate(false).loggers(Logs.class.getName());
    }

    /** Passed to Flyway by class name ({@code loggers}), which it instantiates in place of its auto-detected logging. */
    public static final class Logs implements LogCreator {
        @Override
        public Log createLogger(Class<?> type) {
            return QUIET;
        }
    }

    private static final Log QUIET = new Log() {
        @Override
        public boolean isDebugEnabled() {
            return false;
        }

        @Override
        public void debug(String message) {
        }

        @Override
        public void info(String message) {
        }

        @Override
        public void warn(String message) {
        }

        @Override
        public void error(String message) {
        }

        @Override
        public void error(String message, Exception e) {
        }

        @Override
        public void notice(String message) {
        }
    };
}
