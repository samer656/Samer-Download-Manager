import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

public class Downloader {

    public void download(String fileUrl, String outputFolder) {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .build();

            String fileName = getFileNameFromUrl(fileUrl);

            Path folderPath = Paths.get(outputFolder);
            Files.createDirectories(folderPath);

            Path outputPath = folderPath.resolve(fileName);
            Path partPath = folderPath.resolve(fileName + ".part");

            if (Files.exists(outputPath)) {
                System.out.println("File already exists: " + outputPath);
                System.out.println("Delete it if you want to download it again.");
                return;
            }

            long existingBytes = getExistingBytes(partPath);

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(fileUrl))
                    .GET();

            if (existingBytes > 0) {
                requestBuilder.header("Range", "bytes=" + existingBytes + "-");

                System.out.printf("Found partial file: %.2f MB%n", toMB(existingBytes));
                System.out.println("Trying to resume download...");
            }

            HttpRequest request = requestBuilder.build();

            HttpResponse<InputStream> response = client.send(
                    request,
                    HttpResponse.BodyHandlers.ofInputStream()
            );

            int statusCode = response.statusCode();

            if (statusCode == 416) {
                System.out.println("Resume failed: the server rejected the saved partial file.");
                System.out.println("Delete this file and try again: " + partPath);
                return;
            }

            if (statusCode < 200 || statusCode >= 300) {
                System.out.println("Download failed. Status code: " + statusCode);
                return;
            }

            String contentType = response.headers()
                    .firstValue("Content-Type")
                    .orElse("unknown");

            String acceptRanges = response.headers()
                    .firstValue("Accept-Ranges")
                    .orElse("none");

            long responseContentLength = response.headers()
                    .firstValueAsLong("Content-Length")
                    .orElse(-1);

            boolean resumed = existingBytes > 0 && statusCode == 206;

            if (existingBytes > 0 && statusCode == 200) {
                System.out.println("Server ignored resume request. Starting from zero...");

                existingBytes = 0;
                resumed = false;

                Files.deleteIfExists(partPath);
            }

            long totalSize = getTotalSize(response, existingBytes, responseContentLength);

            System.out.println("Status Code: " + statusCode);
            System.out.println("Content-Type: " + contentType);
            System.out.println("Content-Length: " + responseContentLength + " bytes");
            System.out.println("Accept-Ranges: " + acceptRanges);
            System.out.println("Resume Active: " + resumed);

            if (contentType.toLowerCase().contains("text/html")) {
                System.out.println("This link is a web page, not a direct file.");
                return;
            }

            System.out.println("Downloading: " + fileName);
            System.out.println("Temporary file: " + partPath);
            System.out.println("Final file: " + outputPath);

            try (
                    InputStream inputStream = response.body();
                    OutputStream outputStream = openOutputStream(partPath, resumed)
            ) {
                byte[] buffer = new byte[256 * 1024];

                long downloadedBytes = existingBytes;
                int bytesRead;

                long startTime = System.currentTimeMillis();
                long lastUpdateTime = startTime;
                long lastDownloadedBytes = downloadedBytes;

                double currentSpeed = 0;

                while ((bytesRead = inputStream.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, bytesRead);
                    downloadedBytes += bytesRead;

                    long currentTime = System.currentTimeMillis();

                    if (currentTime - lastUpdateTime >= 500) {
                        long bytesSinceLastUpdate = downloadedBytes - lastDownloadedBytes;
                        double seconds = (currentTime - lastUpdateTime) / 1000.0;

                        double mbSinceLastUpdate = toMB(bytesSinceLastUpdate);
                        currentSpeed = mbSinceLastUpdate / seconds;

                        printProgress(downloadedBytes, totalSize, currentSpeed);

                        lastUpdateTime = currentTime;
                        lastDownloadedBytes = downloadedBytes;
                    }
                }

                printProgress(downloadedBytes, totalSize, currentSpeed);
            }

            Files.move(partPath, outputPath, StandardCopyOption.REPLACE_EXISTING);

            System.out.println("\nDownload completed successfully!");

        } catch (Exception e) {
            System.out.println("Error: " + e.getMessage());
        }
    }

    private long getExistingBytes(Path partPath) throws IOException {
        if (Files.exists(partPath)) {
            return Files.size(partPath);
        }

        return 0;
    }

    private OutputStream openOutputStream(Path partPath, boolean append) throws IOException {
        if (append) {
            return Files.newOutputStream(
                    partPath,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        }

        return Files.newOutputStream(
                partPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING
        );
    }

    private long getTotalSize(
            HttpResponse<InputStream> response,
            long existingBytes,
            long responseContentLength
    ) {
        String contentRange = response.headers()
                .firstValue("Content-Range")
                .orElse("");

        if (!contentRange.isEmpty()) {
            long totalSizeFromRange = getTotalSizeFromContentRange(contentRange);

            if (totalSizeFromRange > 0) {
                return totalSizeFromRange;
            }
        }

        if (responseContentLength > 0) {
            return existingBytes + responseContentLength;
        }

        return -1;
    }

    private long getTotalSizeFromContentRange(String contentRange) {
        int slashIndex = contentRange.lastIndexOf('/');

        if (slashIndex == -1 || slashIndex == contentRange.length() - 1) {
            return -1;
        }

        String totalSizeText = contentRange.substring(slashIndex + 1).trim();

        if (totalSizeText.equals("*")) {
            return -1;
        }

        try {
            return Long.parseLong(totalSizeText);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private String getFileNameFromUrl(String fileUrl) {
        String path = URI.create(fileUrl).getPath();

        if (path == null || path.isEmpty() || path.endsWith("/")) {
            return "downloaded_file";
        }

        return path.substring(path.lastIndexOf("/") + 1);
    }

    private void printProgress(long downloadedBytes, long totalSize, double currentSpeed) {
        if (totalSize > 0) {
            double progress = downloadedBytes * 100.0 / totalSize;

            System.out.printf(
                    "\rProgress: %.2f%% | Downloaded: %.2f MB / %.2f MB | Speed: %.2f MB/s",
                    progress,
                    toMB(downloadedBytes),
                    toMB(totalSize),
                    currentSpeed
            );
        } else {
            System.out.printf(
                    "\rDownloaded: %.2f MB | Speed: %.2f MB/s",
                    toMB(downloadedBytes),
                    currentSpeed
            );
        }
    }

    private double toMB(long bytes) {
        return bytes / 1024.0 / 1024.0;
    }
}