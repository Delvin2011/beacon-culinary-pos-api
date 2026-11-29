package com.optimumscs.pos.common;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T1-7: no customer's name is built into the app; each customer's name comes from its own settings. So "beacon"
 * (any case) may not appear in src/main at all, except in the applied migrations (src/main/resources/db/migration),
 * which hold the demo data and are never edited. (The package, main class and logging names were renamed on
 * 2026-11-27.)
 */
class NoBeaconInMainTest {
    private static final Path ROOT = Path.of("src", "main");
    private static final Path APPLIED_MIGRATIONS = ROOT.resolve(Path.of("resources", "db", "migration"));
    private static final Pattern BEACON = Pattern.compile("beacon", Pattern.CASE_INSENSITIVE);

    @Test
    void srcMain_namesNoCustomer() throws IOException {
        assertThat(ROOT).isDirectory();
        var found = new ArrayList<String>();
        try (var files = Files.walk(ROOT)) {
            for (var file : files.filter(Files::isRegularFile).filter(f -> !f.startsWith(APPLIED_MIGRATIONS)).toList()) {
                var lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    if (BEACON.matcher(lines.get(i)).find()) {
                        found.add(ROOT.relativize(file) + ":" + (i + 1) + "  " + lines.get(i).strip());
                    }
                }
            }
        }
        assertThat(found).as("A customer's name belongs in its own settings, not in the code").isEmpty();
    }

    @Test
    void theGuardCatchesANameInAnyCase() {
        assertThat(BEACON.matcher("name: beacon-culinary-api").find()).isTrue();
        assertThat(BEACON.matcher("\"Beacon Culinary\"").find()).isTrue();
        assertThat(BEACON.matcher("LOGGING_LEVEL_COM_BEACONCULINARY=DEBUG").find()).isTrue();
        assertThat(BEACON.matcher("package com.optimumscs.pos;").find()).isFalse();
    }
}
