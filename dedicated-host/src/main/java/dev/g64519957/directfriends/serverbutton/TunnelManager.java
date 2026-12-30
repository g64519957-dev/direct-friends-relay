package dev.g64519957.directfriends.serverbutton;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Starts a small, official Playit agent alongside the actual Minecraft dedicated server.
 * The player explicitly approves first download and links the agent using Playit's site.
 * This component never opens router ports, starts another Minecraft instance or runs a proxy JVM.
 */
public final class TunnelManager {
    private static final String VERSION = "2.1.1";
    private static final URI DOWNLOAD = URI.create(
        "https://github.com/playit-cloud/playit-agent/releases/download/v" + VERSION
            + "/playit-windows-x86_64.exe");
    // Upstream release SHA256 (v2.1.1, official playit-cloud GitHub release).
    private static final String SHA256 = "4e3e16e0200042ab727b392ebbf0a56200eb0cacb77215476b9952fa52174e6e";
    private static final Path FILE = ServerManager.DIRECTORY.resolve("tools")
        .resolve("playit-windows-x86_64.exe");
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(20))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();
    private static final AtomicBoolean BUSY = new AtomicBoolean(false);
    private static final Pattern CLAIM = Pattern.compile(
        "https://(?:www\\.)?playit\\.gg/[^\\s\\\"'<>\\u001b]+",
        Pattern.CASE_INSENSITIVE);
    private static volatile Process process;
    private static volatile URI setupUrl = URI.create("https://playit.gg/account/agents/");
    private static volatile String status = "выключен";

    static {
        // Do not leave a tunnel running after the game closes.
        Runtime.getRuntime().addShutdownHook(new Thread(TunnelManager::stop, "df-tunnel-shutdown"));
    }

    private TunnelManager() {}

    public static boolean isBusy() { return BUSY.get(); }
    public static boolean isRunning() { return process != null && process.isAlive(); }
    public static boolean isInstalled() { return Files.isRegularFile(FILE); }
    public static URI setupLink() { return setupUrl; }
    public static String buttonLabel() {
        if (BUSY.get()) return "DF Туннель: подготовка";
        if (isRunning()) return "DF Туннель: выключить";
        if (status.startsWith("Ошибка")) return "DF Туннель: ошибка (повторить)";
        return "DF Туннель: включить";
    }

    public static void start() {
        if (isRunning() || !BUSY.compareAndSet(false, true)) return;
        Thread worker = new Thread(() -> {
            try {
                String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
                String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
                if (!os.contains("win") || !(arch.equals("amd64") || arch.equals("x86_64")))
                    throw new UnsupportedOperationException("Сейчас поддерживается Windows x64");
                Files.createDirectories(FILE.getParent());
                ensureTrustedAgent();
                ProcessBuilder launch = new ProcessBuilder(FILE.toString(), "--stdout");
                launch.directory(FILE.getParent().toFile());
                launch.redirectErrorStream(true);
                process = launch.start();
                status = "запущен";
                BUSY.set(false);
                Process running = process;
                try (var reader = running.inputReader(StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        Matcher matches = CLAIM.matcher(line);
                        while (matches.find()) {
                            String found = matches.group().replaceAll("[.,;)]*$", "");
                            URI u = URI.create(found);
                            if ("https".equals(u.getScheme()) &&
                                ("playit.gg".equals(u.getHost()) || "www.playit.gg".equals(u.getHost()))) {
                                setupUrl = u;
                            }
                        }
                    }
                }
                int exit = running.waitFor();
                if (process == running) {
                    process = null;
                    if (!"выключен".equals(status)) status = "Ошибка: агент завершился (" + exit + ")";
                }
            } catch (Exception ex) {
                status = "Ошибка: " + ex.getClass().getSimpleName();
                System.err.println("[DF Tunnel] " + ex);
            } finally {
                BUSY.set(false);
            }
        }, "directfriends-playit-agent");
        worker.setDaemon(true);
        worker.start();
    }

    public static void stop() {
        Process current = process;
        if (current != null && current.isAlive()) current.destroy();
        status = "выключен";
    }

    private static void ensureTrustedAgent() throws Exception {
        if (Files.isRegularFile(FILE)) {
            if (verify(FILE)) return;
            Files.delete(FILE);
        }
        Path partial = FILE.resolveSibling("playit.exe.partial");
        HttpRequest req = HttpRequest.newBuilder(DOWNLOAD).GET()
            .header("User-Agent", "DirectFriends-ServerButton/0.1")
            .timeout(Duration.ofMinutes(3))
            .build();
        HttpResponse<InputStream> response = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200)
            throw new IllegalStateException("Playit download HTTP " + response.statusCode());
        try (InputStream source = response.body(); OutputStream dest = Files.newOutputStream(partial)) {
            byte[] buf = new byte[16384];
            int n;
            long total = 0;
            while ((n = source.read(buf)) != -1) {
                total += n;
                if (total > 35_000_000L)
                    throw new IllegalStateException("Unexpectedly large Playit download");
                dest.write(buf, 0, n);
            }
        } catch (Exception ex) {
            Files.deleteIfExists(partial);
            throw ex;
        }
        if (!verify(partial)) {
            Files.deleteIfExists(partial);
            throw new IllegalStateException("SHA-256 Playit mismatch");
        }
        Files.move(partial, FILE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static boolean verify(Path file) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[16384];
            int n;
            while ((n = in.read(buffer)) != -1) sha.update(buffer, 0, n);
        }
        return SHA256.equals(HexFormat.of().formatHex(sha.digest()));
    }
}
