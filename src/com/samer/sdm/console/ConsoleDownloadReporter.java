package com.samer.sdm.console;

import com.samer.sdm.download.DownloadProgress;
import com.samer.sdm.download.DownloadReporter;
import com.samer.sdm.download.DownloadResponseDetails;

/**
 * Console presentation for download events.
 *
 * <p>Keeping formatting here prevents the core downloader from depending on
 * terminal output and allows a GUI to provide a different reporter later.</p>
 */
public final class ConsoleDownloadReporter implements DownloadReporter {
    private boolean progressLineActive;

    @Override
    public void info(String message) {
        finishProgressLine();
        System.out.println(message);
    }

    @Override
    public void error(String message) {
        finishProgressLine();
        System.err.println(message);
    }

    @Override
    public void responseReceived(DownloadResponseDetails response) {
        finishProgressLine();
        System.out.println("Status Code: " + response.statusCode());
        System.out.println("Content-Type: " + response.contentType());
        System.out.println("Content-Length: " + formatContentLength(response.responseLength()));
        System.out.println("Accept-Ranges: " + response.acceptRanges());
        System.out.println("Resume Active: " + response.resumed());
        System.out.println("Downloading: " + response.outputPath().getFileName());
        System.out.println("Temporary file: " + response.partialPath());
        System.out.println("Final file: " + response.outputPath());
    }

    @Override
    public void progressChanged(DownloadProgress progress) {
        progressLineActive = true;

        if (progress.hasKnownTotal()) {
            System.out.printf(
                    "\rProgress: %.2f%% | Downloaded: %.2f MB / %.2f MB | Speed: %.2f MB/s",
                    progress.percentage(),
                    progress.downloadedMegabytes(),
                    progress.totalMegabytes(),
                    progress.megabytesPerSecond()
            );
            return;
        }

        System.out.printf(
                "\rDownloaded: %.2f MB | Speed: %.2f MB/s",
                progress.downloadedMegabytes(),
                progress.megabytesPerSecond()
        );
    }

    private String formatContentLength(long responseLength) {
        return responseLength >= 0 ? responseLength + " bytes" : "unknown";
    }

    private void finishProgressLine() {
        if (progressLineActive) {
            System.out.println();
            progressLineActive = false;
        }
    }
}
