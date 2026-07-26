package com.samer.sdm.download;

/**
 * Immutable snapshot of the current transfer progress.
 *
 * @param downloadedBytes bytes currently stored in the partial file
 * @param totalBytes expected final size, or {@code -1} when unknown
 * @param megabytesPerSecond transfer speed for the latest measurement interval
 */
public record DownloadProgress(
        long downloadedBytes,
        long totalBytes,
        double megabytesPerSecond
) {
    public boolean hasKnownTotal() {
        return totalBytes > 0;
    }

    public double percentage() {
        if (!hasKnownTotal()) {
            return -1;
        }
        return Math.min(100, downloadedBytes * 100.0 / totalBytes);
    }

    public double downloadedMegabytes() {
        return toMegabytes(downloadedBytes);
    }

    public double totalMegabytes() {
        return toMegabytes(totalBytes);
    }

    public static double toMegabytes(long bytes) {
        return bytes / 1024.0 / 1024.0;
    }
}
