package com.samer.sdm.download;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Centralizes filesystem operations for resumable partial files.
 */
final class PartialFileStore {
    private PartialFileStore() {
        // Utility class.
    }

    /**
     * Returns the partial file size, or zero when it does not exist.
     */
    static long size(Path partialPath) throws IOException {
        if (!Files.exists(partialPath)) {
            return 0;
        }
        if (!Files.isRegularFile(partialPath)) {
            throw new IOException("Partial download path is not a regular file: " + partialPath);
        }
        return Files.size(partialPath);
    }

    /**
     * Appends during a verified resume and truncates during a fresh download.
     */
    static OutputStream open(Path partialPath, boolean append) throws IOException {
        if (append) {
            return Files.newOutputStream(
                    partialPath,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        }
        return Files.newOutputStream(
                partialPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING
        );
    }

    /**
     * Promotes a completed partial file without replacing an existing destination.
     */
    static void complete(Path partialPath, Path outputPath) throws IOException {
        Files.move(partialPath, outputPath);
    }
}
