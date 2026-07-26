package com.samer.sdm.download;

/**
 * Receives download events without coupling the downloader to a particular UI.
 *
 * <p>The CLI writes these events to the console. The GUI can implement the same
 * interface and update labels, progress bars, and dialogs on its UI thread.</p>
 */
public interface DownloadReporter {
    void info(String message);

    void error(String message);

    void responseReceived(DownloadResponseDetails response);

    void progressChanged(DownloadProgress progress);
}
