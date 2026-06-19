import java.util.Scanner;

public class Main {
    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== SDM - Samer Download Manager ===");

        System.out.print("Enter file URL: ");
        String url = scanner.nextLine().trim();

        String outputFolder = "downloads";

        Downloader downloader = new Downloader();
        downloader.download(url, outputFolder);
    }
}
//https://fsn1-speed.hetzner.com/100MB.bin