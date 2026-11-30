package com.optimumscs.pos.tenancy.secrets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * T3-2: the worker's secret store and how it is read back. A value stored under a name is read under the same name;
 * APP and WORKER secrets go to separate folders, and a reader given the app folder only (the web app) can't read a worker
 * secret; a value is replaced whole; bad names and empty values are refused; no value reaches an exception or the output.
 */
@ExtendWith(OutputCaptureExtension.class)
class FileSecretStoreTest {
    /** Not a real secret: it only has to be recognisable. */
    private static final String VALUE = "Test-Only-Value-3f8a";
    private static final String OTHER = "Test-Only-Other-77d1";

    @TempDir
    Path root;

    @Test
    void aStoredValue_isReadBackUnderItsName_byAReaderGivenItsFolder(CapturedOutput output) {
        var store = store();
        store.put("acme-db-password", VALUE, SecretStore.Audience.APP);
        store.put("acme-db-migration-password", OTHER, SecretStore.Audience.WORKER);

        assertThat(store.exists("acme-db-password", SecretStore.Audience.APP)).isTrue();
        assertThat(store.exists("acme-db-password", SecretStore.Audience.WORKER)).isFalse();
        var worker = new FileSecretResolver(List.of(app(), worker()));
        assertThat(worker.resolve("acme-db-password")).isEqualTo(VALUE);
        assertThat(worker.resolve("acme-db-migration-password")).isEqualTo(OTHER);
        assertThat(output.getAll()).doesNotContain(VALUE).doesNotContain(OTHER);
    }

    @Test
    void theWebAppsReader_hasTheAppFolderOnly_andCantReadAWorkerSecret() {
        var store = store();
        store.put("acme-db-migration-password", OTHER, SecretStore.Audience.WORKER);
        var webApp = new EnvironmentSecretResolver(new MockEnvironment().withProperty("app.secrets.directories", app().toString()));

        assertThatThrownBy(() -> webApp.resolve("acme-db-migration-password"))
                .isInstanceOf(MissingSecretException.class)
                .hasMessage("Secret 'acme-db-migration-password' is not set (environment variable SECRET_ACME_DB_MIGRATION_PASSWORD, "
                        + "or a file named acme-db-migration-password in " + app() + ")")
                .message().doesNotContain(OTHER);
    }

    @Test
    void theEnvironmentComesFirst_thenTheFolders() {
        var store = store();
        store.put("acme-db-login", "pos_acme", SecretStore.Audience.APP);
        store.put("beta-db-login", "pos_beta", SecretStore.Audience.APP);
        var environment = new MockEnvironment().withProperty("app.secrets.directories", " " + app() + " , ")
                .withProperty("SECRET_ACME_DB_LOGIN", "pos_acme_from_env");
        var resolver = new EnvironmentSecretResolver(environment);

        assertThat(resolver.resolve("acme-db-login")).isEqualTo("pos_acme_from_env");
        assertThat(resolver.resolve("beta-db-login")).isEqualTo("pos_beta");
        // Without folders, as before T3-2: the environment only, and the same message.
        assertThatThrownBy(() -> new EnvironmentSecretResolver(new MockEnvironment()).resolve("beta-db-login"))
                .hasMessage("Secret 'beta-db-login' is not set (environment variable SECRET_BETA_DB_LOGIN)");
    }

    @Test
    void aValueIsReplacedWhole_andNoTemporaryFileIsLeft() throws Exception {
        var store = store();
        store.put("acme-db-password", OTHER + OTHER + OTHER, SecretStore.Audience.APP);
        store.put("acme-db-password", VALUE, SecretStore.Audience.APP);

        assertThat(Files.readString(app().resolve("acme-db-password"))).isEqualTo(VALUE);
        try (var files = Files.list(app())) {
            assertThat(files.map(f -> f.getFileName().toString())).containsExactly("acme-db-password");
        }
        if (app().getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertThat(Files.getPosixFilePermissions(app().resolve("acme-db-password")))
                    .isEqualTo(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        }
    }

    @Test
    void badNamesAndEmptyValues_areRefused_namingNoValue() {
        var store = store();
        for (var bad : List.of("Acme_DB", "../acme", "acme/db", "acme--db", "")) {
            assertThatThrownBy(() -> store.put(bad, VALUE, SecretStore.Audience.APP))
                    .as("[" + bad + "]").isInstanceOf(IllegalArgumentException.class)
                    .message().doesNotContain(VALUE);
        }
        assertThatThrownBy(() -> store.put("acme-db-password", "", SecretStore.Audience.APP))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FileSecretResolver(List.of(app())).resolve("../etc/passwd"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(FileSecretResolver.directories(null)).isEmpty();
        assertThat(FileSecretResolver.directories(" ")).isEmpty();
    }

    private FileSecretStore store() {
        return new FileSecretStore(app(), worker());
    }

    private Path app() {
        return root.resolve("app");
    }

    private Path worker() {
        return root.resolve("worker");
    }
}
