package com.samer.sdm;

import com.samer.sdm.download.Downloader;

import java.util.Scanner;

/**
 * Command-line entry point for SDM.
 *
 * <p>The URL can be supplied as the first command-line argument. If it is omitted,
 * the program asks for it interactively. An optional second argument selects the
 * output directory; otherwise files are stored in {@code downloads}.</p>
 */
public final class Main {
    private static final String DEFAULT_OUTPUT_FOLDER = "downloads";

    private Main() {
        // Utility class: it should never be instantiated.
    }

    public static void main(String[] args) {
        System.out.println("=== SDM - Samer Download Manager ===");

        // Supporting arguments makes the program scriptable while preserving interactive use.
        String fileUrl = args.length > 0 ? args[0].trim() : promptForUrl();
        String outputFolder = args.length > 1 ? args[1].trim() : DEFAULT_OUTPUT_FOLDER;

        Downloader downloader = new Downloader();
        boolean successful = downloader.download(fileUrl, outputFolder);

        // A non-zero exit code lets scripts and terminals detect download failures.
        System.exit(successful ? 0 : 1);
    }

    /**
     * Reads a URL from standard input. Returning an empty string when no input is
     * available allows {@link Downloader} to display one consistent validation error.
     */
    private static String promptForUrl() {
        System.out.print("Enter file URL: ");
        Scanner scanner = new Scanner(System.in);
        return scanner.hasNextLine() ? scanner.nextLine().trim() : "";
    }
}
