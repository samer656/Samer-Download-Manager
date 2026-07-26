package com.samer.sdm.download;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * Validated URL and filesystem paths for one download.
 */
record DownloadTarget(
        URI uri,
        Path directory,
        Path outputPath,
        Path partialPath
) {
    private static final Pattern WINDOWS_RESERVED_NAME = Pattern.compile(
            "(?i)^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?$"
    );
    private static final int MAX_FILENAME_LENGTH = 240;
    private static final String FALLBACK_FILENAME = "downloaded_file";

    /**
     * Validates user input and derives safe final and partial paths.
     */
    static DownloadTarget from(String fileUrl, String outputFolder) {
        URI uri = parseHttpUri(fileUrl);
        Path directory = parseOutputDirectory(outputFolder);
        String fileName = getSafeFileName(uri);

        return new DownloadTarget(
                uri,
                directory,
                directory.resolve(fileName),
                directory.resolve(fileName + ".part")
        );
    }

    private static URI parseHttpUri(String fileUrl) {
        if (fileUrl == null || fileUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("The URL cannot be empty.");
        }

        final URI uri;
        try {
            uri = new URI(fileUrl.trim());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("The URL is not valid.", e);
        }

        String scheme = uri.getScheme();
        if (scheme == null
                || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("Only HTTP and HTTPS URLs are supported.");
        }
        if (uri.getHost() == null) {
            throw new IllegalArgumentException("The URL must include a host name.");
        }
        return uri;
    }

    private static Path parseOutputDirectory(String outputFolder) {
        if (outputFolder == null || outputFolder.trim().isEmpty()) {
            throw new IllegalArgumentException("The output folder cannot be empty.");
        }
        return Path.of(outputFolder).toAbsolutePath().normalize();
    }

    /**
     * Converts the final URL path segment into a portable filename.
     */
    private static String getSafeFileName(URI uri) {
        String path = uri.getPath();
        if (path == null || path.isEmpty() || path.endsWith("/")) {
            return FALLBACK_FILENAME;
        }

        String candidate = path.substring(path.lastIndexOf('/') + 1)
                .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_")
                .replaceAll("[. ]+$", "")
                .trim();

        if (candidate.isEmpty() || candidate.equals(".") || candidate.equals("..")) {
            return FALLBACK_FILENAME;
        }
        if (WINDOWS_RESERVED_NAME.matcher(candidate).matches()) {
            candidate = "_" + candidate;
        }

        // Leave room for the ".part" suffix within common filesystem limits.
        return candidate.length() > MAX_FILENAME_LENGTH
                ? candidate.substring(0, MAX_FILENAME_LENGTH)
                : candidate;
    }
}
