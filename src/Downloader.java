import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public class Downloader {

    public void download(String fileUrl, String outputFolder) {
        try {
            HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();

            HttpRequest request = HttpRequest.newBuilder().uri(URI.create(fileUrl)).GET().build();

            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());

            int statusCode = response.statusCode();

            if (statusCode < 200 || statusCode >= 300) {
                System.out.println("Download failed. Status code: " + statusCode);
                return;
            }

            long totalSize = response.headers().firstValueAsLong("Content-Length").orElse(-1);

            String contentType = response.headers()
                    .firstValue("Content-Type")
                    .orElse("unknown");

            String acceptRanges = response.headers()
                    .firstValue("Accept-Ranges")
                    .orElse("none");

            boolean supportsRange = acceptRanges.equalsIgnoreCase("bytes");

            System.out.println("Status Code: " + statusCode);
            System.out.println("Content-Type: " + contentType);
            System.out.println("Content-Length: " + totalSize + " bytes");
            System.out.println("Accept-Ranges: " + acceptRanges);
            System.out.println("Supports Resume: " + supportsRange);

            if (contentType.toLowerCase().contains("text/html")) {
                System.out.println("This link is a web page, not a direct file.");
                return;
            }

            String fileName = getFileNameFromUrl(fileUrl);

            Path folderPath = Paths.get(outputFolder);
            Files.createDirectories(folderPath);

            Path outputPath = folderPath.resolve(fileName);

            System.out.println("Downloading: " + fileName);
            System.out.println("Saving to: " + outputPath);

            try (
                    InputStream inputStream = response.body();
                    OutputStream outputStream = Files.newOutputStream(outputPath)
            ) {
                byte[] buffer = new byte[256 * 1024];
                long downloadedBytes = 0;
                int bytesRead;

                long startTime = System.currentTimeMillis();
                long lastUpdateTime= startTime;
                long lastDownloadedBytes=0;

                double currentSpeed=0;

                while ((bytesRead = inputStream.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, bytesRead);
                    downloadedBytes += bytesRead;

                    long currentTime = System.currentTimeMillis();

                    if (currentTime - lastUpdateTime >= 500) {
                        long bytesSinceLastUpdate = downloadedBytes - lastDownloadedBytes;
                        double seconds = (currentTime - lastUpdateTime) / 1000.0;

                        double mbSinceLastUpdate = bytesSinceLastUpdate / (1024.0 * 1024.0);
                        currentSpeed = mbSinceLastUpdate / seconds;

                        printProgress(downloadedBytes, totalSize, currentSpeed);

                        lastUpdateTime = currentTime;
                        lastDownloadedBytes = downloadedBytes;
                    }
                }

                printProgress(downloadedBytes, totalSize, currentSpeed);
            }

            System.out.println("\nDownload completed successfully!");

        } catch (Exception e) {
            System.out.println("Error: " + e.getMessage());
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
                    downloadedBytes / 1024.0 / 1024.0,
                    totalSize / 1024.0 / 1024.0,
                    currentSpeed
            );
        } else {
            System.out.printf(
                    "\rDownloaded: %.2f MB | Speed: %.2f MB/s",
                    downloadedBytes / 1024.0 / 1024.0,
                    currentSpeed
            );
        }
    }
}