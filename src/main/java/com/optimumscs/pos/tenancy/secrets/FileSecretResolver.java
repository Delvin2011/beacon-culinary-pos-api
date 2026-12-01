package com.optimumscs.pos.tenancy.secrets;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * T3-2: secrets from the folders {@link FileSecretStore} writes: the file named after the secret, in the first folder that
 * has it. A process is given only the folders it may read: the web app the app folder, the worker and the migration
 * command both. Each call reads the file afresh; nothing is cached, logged or put in an exception.
 */
public final class FileSecretResolver implements SecretResolver {
    private final List<Path> directories;

    public FileSecretResolver(List<Path> directories) {
        this.directories = List.copyOf(directories);
    }

    /** The folders in a setting such as APP_SECRETS_DIRECTORIES: comma-separated; blank or null gives none. */
    public static List<Path> directories(String setting) {
        if (setting == null || setting.isBlank()) {
            return List.of();
        }
        return Arrays.stream(setting.split(",")).map(String::trim).filter(s -> !s.isEmpty()).map(Path::of).toList();
    }

    public List<Path> directories() {
        return directories;
    }

    /** The value, if a folder has it (an empty file counts as none). */
    public Optional<String> find(String secretName) {
        SecretNames.require(secretName);
        for (var directory : directories) {
            var file = directory.resolve(secretName);
            if (Files.isRegularFile(file)) {
                try {
                    var value = Files.readString(file, StandardCharsets.UTF_8);
                    if (!value.isEmpty()) {
                        return Optional.of(value);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException("Secret '" + secretName + "' couldn't be read from " + directory, e);
                }
            }
        }
        return Optional.empty();
    }

    @Override
    public String resolve(String secretName) {
        return find(secretName).orElseThrow(() -> new MissingSecretException(secretName, where(secretName)));
    }

    /** Where a secret was looked for, for a {@link MissingSecretException}. */
    public String where(String secretName) {
        return "a file named " + secretName + " in " + (directories.isEmpty() ? "no secrets folder"
                : directories.stream().map(Path::toString).collect(Collectors.joining(", ")));
    }
}
