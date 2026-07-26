package com.samer.sdm.download;

import java.nio.file.Path;

/**
 * Response and destination details useful for a console or graphical interface.
 */
public record DownloadResponseDetails(
        int statusCode,
        String contentType,
        long responseLength,
        String acceptRanges,
        boolean resumed,
        Path partialPath,
        Path outputPath
) {
}
