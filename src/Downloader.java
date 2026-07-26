import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Downloads HTTP or HTTPS resources to disk with support for resuming an
 * interrupted download.
 *
 * <p>Data is first written to a file ending in {@code .part}. When the transfer
 * finishes and its size is valid, that temporary file is moved to the final
 * filename. If a transfer fails, the partial file is intentionally kept so the
 * next run can request only the missing bytes.</p>
 *
 * <p>This class prints status and progress information directly to the console.
 * The public {@link #download(String, String)} method returns a success flag so
 * callers can also react programmatically.</p>
 */
public final class Downloader {
    // A larger buffer reduces disk writes without requiring excessive memory.
    private static final int BUFFER_SIZE = 256 * 1024;

    // Limit progress redraws so console output remains readable and inexpensive.
    private static final long PROGRESS_UPDATE_INTERVAL_MS = 500;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    // Example matched value: "bytes 1000-1999/5000".
    private static final Pattern CONTENT_RANGE_PATTERN = Pattern.compile(
            "bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)",
            Pattern.CASE_INSENSITIVE
    );

    // A 416 response normally uses this form: "bytes */5000".
    private static final Pattern UNSATISFIED_RANGE_PATTERN = Pattern.compile(
            "bytes\\s+\\*/(\\d+)",
            Pattern.CASE_INSENSITIVE
    );

    // These names are invalid as filenames on Windows, even when an extension is present.
    private static final Pattern WINDOWS_RESERVED_NAME = Pattern.compile(
            "(?i)^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?$"
    );

    private HttpClient httpClient;

    /**
     * Downloads a file and keeps incomplete data in a .part file so a later run can resume it.
     *
     * <p>The existing final file is never overwritten. A valid partial file causes
     * the request to include a {@code Range} header. The partial file is promoted
     * to the final filename only after the response has been fully received and
     * its size has been checked when the server reports a total size.</p>
     *
     * @param fileUrl HTTP or HTTPS URL of the file to download
     * @param outputFolder directory in which the final and partial files are stored
     * @return {@code true} when the requested file is available at the destination
     */
    public boolean download(String fileUrl, String outputFolder) {
        try {
            // Validate all user-controlled values before making a network request.
            URI uri = parseHttpUri(fileUrl);
            Path downloadDirectory = parseOutputDirectory(outputFolder);
            Files.createDirectories(downloadDirectory);

            String fileName = getSafeFileName(uri);
            Path outputPath = downloadDirectory.resolve(fileName);
            Path partialPath = downloadDirectory.resolve(fileName + ".part");

            if (Files.exists(outputPath)) {
                if (!Files.isRegularFile(outputPath)) {
                    throw new IOException("Destination is not a regular file: " + outputPath);
                }
                System.out.println("File already exists: " + outputPath);
                System.out.println("Delete it if you want to download it again.");
                return true;
            }

            long partialSize = getPartialFileSize(partialPath);
            HttpRequest request = createRequest(uri, partialSize);

            if (partialSize > 0) {
                System.out.printf("Found partial file: %.2f MB%n", toMegabytes(partialSize));
                System.out.println("Trying to resume download...");
            }

            HttpResponse<InputStream> response = getHttpClient().send(
                    request,
                    HttpResponse.BodyHandlers.ofInputStream()
            );

            // Always close the body, including for rejected HTTP responses.
            try (InputStream responseBody = response.body()) {
                return handleResponse(
                        response,
                        responseBody,
                        fileName,
                        outputPath,
                        partialPath,
                        partialSize
                );
            }
        } catch (IllegalArgumentException e) {
            System.err.println("Invalid download request: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Download interrupted. The partial file was kept for resuming.");
        } catch (IOException e) {
            System.err.println("Download failed: " + describe(e));
            System.err.println("Any partial file was kept for resuming.");
        }

        return false;
    }

    /**
     * Creates the shared HTTP client only when a real network request is needed.
     * Reusing one client also allows the JDK to reuse connections between downloads.
     */
    private synchronized HttpClient getHttpClient() {
        if (httpClient == null) {
            httpClient = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(REQUEST_TIMEOUT)
                    .build();
        }
        return httpClient;
    }

    /**
     * Validates the server response, streams its body to the partial file, and
     * promotes the partial file when the transfer is complete.
     */
    private boolean handleResponse(
            HttpResponse<InputStream> response,
            InputStream responseBody,
            String fileName,
            Path outputPath,
            Path partialPath,
            long partialSize
    ) throws IOException {
        int statusCode = response.statusCode();

        // HTTP 416 requires special handling because the partial file may already be complete.
        if (statusCode == 416) {
            return handleUnsatisfiedRange(response, outputPath, partialPath, partialSize);
        }

        if (statusCode < 200 || statusCode >= 300) {
            System.err.println("Download failed. HTTP status: " + statusCode);
            return false;
        }

        boolean resumed = partialSize > 0 && statusCode == 206;
        long startingByte = resumed ? partialSize : 0;
        Optional<ContentRange> contentRange = parseContentRange(response);

        /*
         * Never append a 206 response unless it starts exactly where the local
         * partial file ends. Appending a mismatched range would silently corrupt
         * the downloaded file.
         */
        if (resumed && !isValidResumeRange(contentRange, partialSize)) {
            System.err.println("Resume failed: the server returned an unexpected Content-Range.");
            System.err.println("The partial file was kept unchanged: " + partialPath);
            return false;
        }

        // HTTP 200 means the server ignored Range, so the partial file must be replaced.
        if (partialSize > 0 && statusCode == 200) {
            System.out.println("Server ignored the resume request. Restarting from zero...");
        }

        String contentType = response.headers()
                .firstValue("Content-Type")
                .orElse("unknown");
        if (contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
            System.err.println("Download rejected: the URL points to a web page, not a direct file.");
            return false;
        }

        long responseLength = response.headers()
                .firstValueAsLong("Content-Length")
                .orElse(-1);
        long totalSize = determineTotalSize(contentRange, startingByte, responseLength);

        printResponseSummary(response, contentType, responseLength, resumed);
        System.out.println("Downloading: " + fileName);
        System.out.println("Temporary file: " + partialPath);
        System.out.println("Final file: " + outputPath);

        long downloadedBytes = copyResponseBody(
                responseBody,
                partialPath,
                resumed,
                startingByte,
                totalSize
        );

        // Do not rename a truncated or oversized partial file into the final filename.
        if (totalSize >= 0 && downloadedBytes != totalSize) {
            throw new IOException(
                    "Expected " + totalSize + " bytes, but received " + downloadedBytes
                            + " bytes in total"
            );
        }

        moveCompletedFile(partialPath, outputPath);
        System.out.println();
        System.out.println("Download completed successfully!");
        return true;
    }

    /**
     * Builds a GET request. When partial data exists, the Range header asks the
     * server to continue from the first byte that is not available locally.
     */
    private HttpRequest createRequest(URI uri, long partialSize) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(REQUEST_TIMEOUT)
                .GET();

        if (partialSize > 0) {
            builder.header("Range", "bytes=" + partialSize + "-");
        }

        return builder.build();
    }

    /**
     * Parses and validates the supplied URL before it reaches {@link HttpClient}.
     * Only HTTP and HTTPS are accepted because resume behavior depends on HTTP headers.
     */
    private URI parseHttpUri(String fileUrl) {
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

    /**
     * Converts the configured output directory to a normalized absolute path.
     */
    private Path parseOutputDirectory(String outputFolder) {
        if (outputFolder == null || outputFolder.trim().isEmpty()) {
            throw new IllegalArgumentException("The output folder cannot be empty.");
        }
        return Path.of(outputFolder).toAbsolutePath().normalize();
    }

    /**
     * Returns the number of bytes already downloaded, or zero when no partial
     * file exists. Directories and other non-file paths are rejected.
     */
    private long getPartialFileSize(Path partialPath) throws IOException {
        if (!Files.exists(partialPath)) {
            return 0;
        }
        if (!Files.isRegularFile(partialPath)) {
            throw new IOException("Partial download path is not a regular file: " + partialPath);
        }
        return Files.size(partialPath);
    }

    /**
     * Handles HTTP 416 (Range Not Satisfiable).
     *
     * <p>If the server reports that its total size equals the local partial size,
     * the partial file is already complete and can safely be finalizedو Otherwise
     * it is kept unchanged for inspection instead of being deleted automatically.</p>
     */
    private boolean handleUnsatisfiedRange(
            HttpResponse<InputStream> response,
            Path outputPath,
            Path partialPath,
            long partialSize
    ) throws IOException {
        Optional<Long> serverFileSize = parseUnsatisfiedRangeSize(response);

        if (partialSize > 0
                && serverFileSize.isPresent()
                && serverFileSize.get() == partialSize) {
            moveCompletedFile(partialPath, outputPath);
            System.out.println("The partial file was already complete.");
            System.out.println("Download completed successfully!");
            return true;
        }

        System.err.println("Resume failed: the server rejected the saved partial file.");
        System.err.println("The partial file was kept for inspection: " + partialPath);
        return false;
    }

    /**
     * Extracts the total resource size from the special Content-Range format used
     * by a 416 response. In that format, an asterisk replaces the requested byte
     * range and the number after the slash is the complete resource size.
     */
    private Optional<Long> parseUnsatisfiedRangeSize(HttpResponse<?> response) {
        String value = response.headers().firstValue("Content-Range").orElse("");
        Matcher matcher = UNSATISFIED_RANGE_PATTERN.matcher(value.trim());
        if (!matcher.matches()) {
            return Optional.empty();
        }

        try {
            return Optional.of(Long.parseLong(matcher.group(1)));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /**
     * Parses a successful partial-response Content-Range header. Malformed or
     * logically impossible ranges are treated as absent.
     */
    private Optional<ContentRange> parseContentRange(HttpResponse<?> response) {
        String value = response.headers().firstValue("Content-Range").orElse("");
        Matcher matcher = CONTENT_RANGE_PATTERN.matcher(value.trim());
        if (!matcher.matches()) {
            return Optional.empty();
        }

        try {
            long start = Long.parseLong(matcher.group(1));
            long end = Long.parseLong(matcher.group(2));
            long total = matcher.group(3).equals("*")
                    ? -1
                    : Long.parseLong(matcher.group(3));

            if (end < start || (total >= 0 && end >= total)) {
                return Optional.empty();
            }
            return Optional.of(new ContentRange(start, total));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /**
     * Confirms that the server's first returned byte directly follows the bytes
     * already stored in the partial file.
     */
    private boolean isValidResumeRange(Optional<ContentRange> contentRange, long partialSize) {
        if (contentRange.isEmpty()) {
            return false;
        }

        ContentRange range = contentRange.get();
        return range.start == partialSize && (range.totalSize < 0 || range.totalSize >= partialSize);
    }

    /**
     * Determines the final file size using Content-Range when available. For a
     * normal response, Content-Length describes the whole body; for a resumed
     * response, the locally stored bytes must be added.
     *
     * @return total size in bytes, or {@code -1} when the server does not report it
     */
    private long determineTotalSize(
            Optional<ContentRange> contentRange,
            long startingByte,
            long responseLength
    ) {
        if (contentRange.isPresent() && contentRange.get().totalSize >= 0) {
            return contentRange.get().totalSize;
        }
        if (responseLength >= 0) {
            return startingByte + responseLength;
        }
        return -1;
    }

    /**
     * Copies the response stream into the partial file and prints periodic
     * progress updates.
     *
     * <p>Resume mode appends to the partial file. A fresh download truncates it,
     * which is also how SDM safely restarts when a server ignores the Range header.</p>
     *
     * @return total bytes stored in the partial file after copying
     */
    private long copyResponseBody(
            InputStream inputStream,
            Path partialPath,
            boolean append,
            long startingByte,
            long totalSize
    ) throws IOException {
        long downloadedBytes = startingByte;
        long startTime = System.currentTimeMillis();
        long lastUpdateTime = startTime;
        long lastDownloadedBytes = downloadedBytes;
        double currentSpeed = 0;
        byte[] buffer = new byte[BUFFER_SIZE];

        try (OutputStream outputStream = openPartialFile(partialPath, append)) {
            int bytesRead;
            while ((bytesRead = inputStream.read(buffer)) != -1) {
                outputStream.write(buffer, 0, bytesRead);
                downloadedBytes += bytesRead;

                long currentTime = System.currentTimeMillis();
                if (currentTime - lastUpdateTime >= PROGRESS_UPDATE_INTERVAL_MS) {
                    currentSpeed = calculateSpeed(
                            downloadedBytes - lastDownloadedBytes,
                            currentTime - lastUpdateTime
                    );
                    printProgress(downloadedBytes, totalSize, currentSpeed);
                    lastUpdateTime = currentTime;
                    lastDownloadedBytes = downloadedBytes;
                }
            }
        }

        long elapsed = Math.max(1, System.currentTimeMillis() - startTime);
        if (currentSpeed == 0) {
            currentSpeed = calculateSpeed(downloadedBytes - startingByte, elapsed);
        }
        printProgress(downloadedBytes, totalSize, currentSpeed);
        return downloadedBytes;
    }

    /**
     * Opens the partial file in append mode for a valid resume or truncate mode
     * for a new download.
     */
    private OutputStream openPartialFile(Path partialPath, boolean append) throws IOException {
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
     * Finalizes a completed download without replacing an existing destination.
     * This also protects against another process creating the file during download.
     */
    private void moveCompletedFile(Path partialPath, Path outputPath) throws IOException {
        Files.move(partialPath, outputPath);
    }

    /**
     * Derives a portable filename from the URL path and replaces characters that
     * cannot safely be used in common file systems.
     */
    private String getSafeFileName(URI uri) {
        String path = uri.getPath();
        if (path == null || path.isEmpty() || path.endsWith("/")) {
            return "downloaded_file";
        }

        String candidate = path.substring(path.lastIndexOf('/') + 1)
                .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_")
                .replaceAll("[. ]+$", "")
                .trim();

        if (candidate.isEmpty() || candidate.equals(".") || candidate.equals("..")) {
            return "downloaded_file";
        }
        if (WINDOWS_RESERVED_NAME.matcher(candidate).matches()) {
            candidate = "_" + candidate;
        }

        // Leave room for the temporary ".part" suffix within common filename limits.
        return candidate.length() > 240 ? candidate.substring(0, 240) : candidate;
    }

    /**
     * Prints the most useful response metadata for troubleshooting a download.
     */
    private void printResponseSummary(
            HttpResponse<?> response,
            String contentType,
            long responseLength,
            boolean resumed
    ) {
        System.out.println("Status Code: " + response.statusCode());
        System.out.println("Content-Type: " + contentType);
        System.out.println("Content-Length: "
                + (responseLength >= 0 ? responseLength + " bytes" : "unknown"));
        System.out.println("Accept-Ranges: "
                + response.headers().firstValue("Accept-Ranges").orElse("not reported"));
        System.out.println("Resume Active: " + resumed);
    }

    /**
     * Prints either percentage-based progress or downloaded bytes when the total
     * resource size is unknown.
     */
    private void printProgress(long downloadedBytes, long totalSize, double currentSpeed) {
        if (totalSize > 0) {
            double progress = Math.min(100, downloadedBytes * 100.0 / totalSize);
            System.out.printf(
                    "\rProgress: %.2f%% | Downloaded: %.2f MB / %.2f MB | Speed: %.2f MB/s",
                    progress,
                    toMegabytes(downloadedBytes),
                    toMegabytes(totalSize),
                    currentSpeed
            );
        } else {
            System.out.printf(
                    "\rDownloaded: %.2f MB | Speed: %.2f MB/s",
                    toMegabytes(downloadedBytes),
                    currentSpeed
            );
        }
    }

    /**
     * Calculates transfer speed in mebibytes per second for the supplied interval.
     */
    private double calculateSpeed(long bytes, long elapsedMilliseconds) {
        return toMegabytes(bytes) / (elapsedMilliseconds / 1000.0);
    }

    /**
     * Converts bytes to mebibytes (1024 × 1024 bytes).
     */
    private double toMegabytes(long bytes) {
        return bytes / 1024.0 / 1024.0;
    }

    /**
     * Produces a readable error description even when an exception has no message.
     */
    private String describe(Exception exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank()
                ? exception.getClass().getSimpleName()
                : message;
    }

    /**
     * Minimal parsed representation of the Content-Range values needed by SDM.
     */
    private static final class ContentRange {
        private final long start;
        private final long totalSize;

        private ContentRange(long start, long totalSize) {
            this.start = start;
            this.totalSize = totalSize;
        }
    }
}
