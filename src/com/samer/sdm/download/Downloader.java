package com.samer.sdm.download;

import com.samer.sdm.console.ConsoleDownloadReporter;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Coordinates HTTP requests, resume validation, and response streaming.
 *
 * <p>The class contains download workflow decisions only. URL and filename
 * validation live in {@link DownloadTarget}, Content-Range parsing lives in
 * {@link HttpContentRange}, file operations live in {@link PartialFileStore},
 * and user-facing output is sent through {@link DownloadReporter}. Keeping these
 * responsibilities separate makes the same downloader reusable by both the CLI
 * and the upcoming GUI.</p>
 */
public final class Downloader {
    private static final int BUFFER_SIZE = 256 * 1024;
    private static final long PROGRESS_UPDATE_INTERVAL_MS = 500;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final DownloadReporter reporter;
    private HttpClient httpClient;

    /**
     * Creates a downloader that reports status and progress to the console.
     */
    public Downloader() {
        this(new ConsoleDownloadReporter());
    }

    /**
     * Creates a downloader with a custom reporter, such as a GUI controller.
     *
     * @param reporter recipient of status, response, progress, and error events
     */
    public Downloader(DownloadReporter reporter) {
        this.reporter = Objects.requireNonNull(reporter, "reporter");
    }

    /**
     * Downloads a file and preserves incomplete data in a {@code .part} file.
     *
     * <p>An existing final file is never overwritten. If a valid partial file
     * exists, SDM asks the server for the missing bytes. The partial file is moved
     * to its final name only after the transfer completes and its known size is
     * verified.</p>
     *
     * @param fileUrl HTTP or HTTPS URL of the file to download
     * @param outputFolder directory for the final and partial files
     * @return {@code true} when the requested file is available at the destination
     */
    public boolean download(String fileUrl, String outputFolder) {
        try {
            DownloadTarget target = DownloadTarget.from(fileUrl, outputFolder);
            Files.createDirectories(target.directory());

            if (Files.exists(target.outputPath())) {
                return handleExistingOutput(target.outputPath());
            }

            long partialSize = PartialFileStore.size(target.partialPath());
            HttpRequest request = createRequest(target.uri(), partialSize);

            if (partialSize > 0) {
                reporter.info(String.format(
                        Locale.ROOT,
                        "Found partial file: %.2f MB",
                        DownloadProgress.toMegabytes(partialSize)
                ));
                reporter.info("Trying to resume download...");
            }

            HttpResponse<InputStream> response = getHttpClient().send(
                    request,
                    HttpResponse.BodyHandlers.ofInputStream()
            );

            // Always close the response body, including for rejected HTTP responses.
            try (InputStream responseBody = response.body()) {
                return handleResponse(response, responseBody, target, partialSize);
            }
        } catch (IllegalArgumentException e) {
            reporter.error("Invalid download request: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            reporter.error("Download interrupted. The partial file was kept for resuming.");
        } catch (IOException e) {
            reporter.error("Download failed: " + describe(e));
            reporter.error("Any partial file was kept for resuming.");
        }

        return false;
    }

    private boolean handleExistingOutput(Path outputPath) throws IOException {
        if (!Files.isRegularFile(outputPath)) {
            throw new IOException("Destination is not a regular file: " + outputPath);
        }

        reporter.info("File already exists: " + outputPath);
        reporter.info("Delete it if you want to download it again.");
        return true;
    }

    /**
     * Creates the shared client only when a network request is actually needed.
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
     * Validates a response, streams it to the partial file, and finalizes it.
     */
    private boolean handleResponse(
            HttpResponse<InputStream> response,
            InputStream responseBody,
            DownloadTarget target,
            long partialSize
    ) throws IOException {
        int statusCode = response.statusCode();

        if (statusCode == 416) {
            return handleUnsatisfiedRange(response, target, partialSize);
        }
        if (statusCode < 200 || statusCode >= 300) {
            reporter.error("Download failed. HTTP status: " + statusCode);
            return false;
        }

        boolean resumed = partialSize > 0 && statusCode == 206;
        long startingByte = resumed ? partialSize : 0;
        Optional<HttpContentRange> contentRange = HttpContentRange.parse(
                response.headers().firstValue("Content-Range").orElse("")
        );

        /*
         * Never append unless the returned range starts exactly where the local
         * partial file ends. A mismatch would silently corrupt the final file.
         */
        if (resumed && !isValidResumeRange(contentRange, partialSize)) {
            reporter.error("Resume failed: the server returned an unexpected Content-Range.");
            reporter.error("The partial file was kept unchanged: " + target.partialPath());
            return false;
        }

        // HTTP 200 means the server ignored Range, so the old partial data is replaced.
        if (partialSize > 0 && statusCode == 200) {
            reporter.info("Server ignored the resume request. Restarting from zero...");
        }

        String contentType = response.headers()
                .firstValue("Content-Type")
                .orElse("unknown");
        if (contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
            reporter.error("Download rejected: the URL points to a web page, not a direct file.");
            return false;
        }

        long responseLength = response.headers()
                .firstValueAsLong("Content-Length")
                .orElse(-1);
        long totalSize = determineTotalSize(contentRange, startingByte, responseLength);

        reporter.responseReceived(new DownloadResponseDetails(
                statusCode,
                contentType,
                responseLength,
                response.headers().firstValue("Accept-Ranges").orElse("not reported"),
                resumed,
                target.partialPath(),
                target.outputPath()
        ));

        long downloadedBytes = copyResponseBody(
                responseBody,
                target.partialPath(),
                resumed,
                startingByte,
                totalSize
        );

        if (totalSize >= 0 && downloadedBytes != totalSize) {
            throw new IOException(
                    "Expected " + totalSize + " bytes, but received "
                            + downloadedBytes + " bytes in total"
            );
        }

        PartialFileStore.complete(target.partialPath(), target.outputPath());
        reporter.info("Download completed successfully!");
        return true;
    }

    /**
     * Adds a Range header when a partial file contains resumable data.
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
     * Handles HTTP 416, which can indicate that the partial file is already complete.
     */
    private boolean handleUnsatisfiedRange(
            HttpResponse<InputStream> response,
            DownloadTarget target,
            long partialSize
    ) throws IOException {
        Optional<Long> serverFileSize = HttpContentRange.parseUnsatisfiedTotal(
                response.headers().firstValue("Content-Range").orElse("")
        );

        if (partialSize > 0
                && serverFileSize.isPresent()
                && serverFileSize.get() == partialSize) {
            PartialFileStore.complete(target.partialPath(), target.outputPath());
            reporter.info("The partial file was already complete.");
            reporter.info("Download completed successfully!");
            return true;
        }

        reporter.error("Resume failed: the server rejected the saved partial file.");
        reporter.error("The partial file was kept for inspection: " + target.partialPath());
        return false;
    }

    private boolean isValidResumeRange(
            Optional<HttpContentRange> contentRange,
            long partialSize
    ) {
        return contentRange.isPresent() && contentRange.get().startsAt(partialSize);
    }

    /**
     * Determines the expected final size, or {@code -1} when it is unknown.
     */
    private long determineTotalSize(
            Optional<HttpContentRange> contentRange,
            long startingByte,
            long responseLength
    ) {
        if (contentRange.isPresent() && contentRange.get().hasKnownTotal()) {
            return contentRange.get().totalSize();
        }
        return responseLength >= 0 ? startingByte + responseLength : -1;
    }

    /**
     * Copies response bytes into the partial file and publishes progress events.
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

        try (OutputStream outputStream = PartialFileStore.open(partialPath, append)) {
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
                    reporter.progressChanged(new DownloadProgress(
                            downloadedBytes,
                            totalSize,
                            currentSpeed
                    ));
                    lastUpdateTime = currentTime;
                    lastDownloadedBytes = downloadedBytes;
                }
            }
        }

        long elapsed = Math.max(1, System.currentTimeMillis() - startTime);
        if (currentSpeed == 0) {
            currentSpeed = calculateSpeed(downloadedBytes - startingByte, elapsed);
        }
        reporter.progressChanged(new DownloadProgress(downloadedBytes, totalSize, currentSpeed));
        return downloadedBytes;
    }

    private double calculateSpeed(long bytes, long elapsedMilliseconds) {
        return DownloadProgress.toMegabytes(bytes) / (elapsedMilliseconds / 1000.0);
    }

    private String describe(Exception exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank()
                ? exception.getClass().getSimpleName()
                : message;
    }
}
