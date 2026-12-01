package com.optimumscs.pos.tenancy.secrets;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;

/**
 * T3-2: the local {@link SecretStore}: one file per secret, named after the secret, holding only its value (UTF-8, no
 * line break). APP secrets go to one folder, WORKER secrets to another, so the web app is given the first folder only
 * (devstack/.secrets/app read-only in the backend container; devstack/.secrets/worker in the worker's alone). Both are
 * git-ignored. {@link FileSecretResolver} reads them under the same names.
 *
 * <p>A value is written to a temporary file in the same folder and moved over the old one, so a reader sees the old value
 * or the new one, never part of one. Where the file system has POSIX permissions (the containers), the file is readable
 * by its owner only. No exception message holds a value.
 */
public final class FileSecretStore implements SecretStore {
    private final Path appDirectory;
    private final Path workerDirectory;

    public FileSecretStore(Path appDirectory, Path workerDirectory) {
        this.appDirectory = appDirectory;
        this.workerDirectory = workerDirectory;
    }

    @Override
    public void put(String secretName, String value, Audience audience) {
        SecretNames.require(secretName);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("Secret '" + secretName + "': an empty value isn't stored");
        }
        var directory = directory(audience);
        try {
            Files.createDirectories(directory);
            var temporary = directory.resolve("." + secretName + "." + UUID.randomUUID() + ".tmp");
            try {
                Files.writeString(temporary, value, StandardCharsets.UTF_8);
                ownerOnly(temporary);
                try {
                    Files.move(temporary, directory.resolve(secretName), StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temporary, directory.resolve(secretName), StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            // The exception's message names the file (the secret's name), never its value.
            throw new UncheckedIOException("Secret '" + secretName + "' couldn't be stored in " + directory, e);
        }
    }

    @Override
    public boolean exists(String secretName, Audience audience) {
        SecretNames.require(secretName);
        return Files.isRegularFile(directory(audience).resolve(secretName));
    }

    private Path directory(Audience audience) {
        return audience == Audience.APP ? appDirectory : workerDirectory;
    }

    private static void ownerOnly(Path file) throws IOException {
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        }
    }
}
