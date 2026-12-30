package dev.g64519957.directfriends.serverbutton;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.BufferedWriter;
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

/**
 * Independent Mojang Java dedicated server launcher (not an Open-to-LAN wrapper).
 * It does not open a public port or bypass the user's NAT/router/firewall.
 */
public final class ServerManager {
    public static final String VERSION = "1.21.11";
    public static final int PORT = 25565;
    public static final Path DIRECTORY = FabricLoader.getInstance().getGameDir()
            .resolve("direct-friends-dedicated").resolve(VERSION);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20)).build();
    private static final AtomicBoolean BUSY = new AtomicBoolean(false);
    private static volatile Process process;
    private static volatile String status = "Готов к запуску";

    private ServerManager() {}

    public static boolean isBusy() { return BUSY.get(); }
    public static boolean isRunning() { return process != null && process.isAlive(); }
    public static boolean hasAcceptedEula() {
        try {
            return Files.exists(DIRECTORY.resolve("eula.txt")) &&
                Files.readString(DIRECTORY.resolve("eula.txt")).contains("eula=true");
        } catch (Exception ex) { return false; }
    }
    public static String buttonLabel() {
        if (BUSY.get()) return "DF Сервер: " + status;
        if (isRunning()) return "DF Сервер: Остановить";
        if (status.startsWith("Ошибка")) return "DF Сервер: " + status;
        return "DF: Создать сервер 1.21.11";
    }

    public static void start(boolean eulaApproved) {
        if (isRunning() || !BUSY.compareAndSet(false, true)) return;
        Thread worker = new Thread(() -> {
            try {
                Files.createDirectories(DIRECTORY);
                if (!hasAcceptedEula()) {
                    if (!eulaApproved)
                        throw new IllegalStateException("Нужно принять Minecraft EULA");
                    Files.writeString(DIRECTORY.resolve("eula.txt"),
                            "# Accepted from the game's explicit confirmation screen\neula=true\n",
                            StandardCharsets.UTF_8);
                }
                status = "скачивание";
                installOfficialServer();
                writeDefaultProperties();
                status = "запуск";
                String bin = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")
                        ? "javaw.exe" : "java";
                Path javaExe = Path.of(System.getProperty("java.home"), "bin", bin);
                ProcessBuilder builder = new ProcessBuilder(javaExe.toString(),
                        "-Xms512M", "-Xmx1536M", "-jar", "server.jar", "nogui");
                builder.directory(DIRECTORY.toFile());
                builder.redirectErrorStream(true);
                process = builder.start();
                BUSY.set(false); // The launched server is interactive; allow Stop while logs are read.
                status = "запускается";
                Process current = process;
                try (BufferedReader lines = current.inputReader(StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = lines.readLine()) != null) {
                        System.out.println("[DF Dedicated] " + line);
                        if (line.contains("Done (")) status = "запущен";
                    }
                }
                int exit = current.waitFor();
                if (process == current) process = null;
                status = exit == 0 ? "Готов к запуску" : "Ошибка: код " + exit;
            } catch (Exception ex) {
                status = "Ошибка: " + ex.getClass().getSimpleName();
                System.err.println("[DF Dedicated] Failed to start: " + ex);
            } finally { BUSY.set(false); }
        }, "directfriends-dedicated-server");
        worker.setDaemon(true);
        worker.start();
    }

    public static void stop() {
        Process current = process;
        if (current == null || !current.isAlive()) return;
        status = "остановка";
        new Thread(() -> {
            try {
                BufferedWriter input = new BufferedWriter(
                        new OutputStreamWriter(current.getOutputStream(), StandardCharsets.UTF_8));
                input.write("stop\n");
                input.flush();
            } catch (Exception ex) {
                System.err.println("[DF Dedicated] Stop command failed: " + ex);
            }
        }, "directfriends-server-stop").start();
    }

    private static void writeDefaultProperties() throws Exception {
        Path properties = DIRECTORY.resolve("server.properties");
        if (!Files.exists(properties)) {
            Files.writeString(properties,
                "# Created by Direct Friends Dedicated Server Button\n" +
                "server-port=25565\nserver-ip=\n" +
                "online-mode=true\nenforce-secure-profile=true\n" +
                "motd=Direct Friends Dedicated Minecraft Server\n" +
                "enable-rcon=false\nmax-players=10\n" +
                "white-list=false\n",
                StandardCharsets.UTF_8);
        }
    }

    private static void installOfficialServer() throws Exception {
        Path jar = DIRECTORY.resolve("server.jar");
        if (Files.isRegularFile(jar)) return;
        URI manifest = URI.create("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json");
        JsonObject index = getJson(manifest);
        JsonArray versions = index.getAsJsonArray("versions");
        String metadataUrl = null;
        for (JsonElement element : versions) {
            JsonObject entry = element.getAsJsonObject();
            if (VERSION.equals(entry.get("id").getAsString())) {
                metadataUrl = entry.get("url").getAsString();
                break;
            }
        }
        if (metadataUrl == null) throw new IllegalStateException("Версия не найдена у Mojang");
        JsonObject download = getJson(safeMojangUri(metadataUrl))
                .getAsJsonObject("downloads").getAsJsonObject("server");
        URI downloadUri = safeMojangUri(download.get("url").getAsString());
        String expectedSha1 = download.get("sha1").getAsString();
        if (!expectedSha1.matches("[0-9a-f]{40}"))
            throw new IllegalStateException("Неверная контрольная сумма");
        HttpRequest req = HttpRequest.newBuilder(downloadUri)
                .timeout(Duration.ofMinutes(3)).GET().build();
        HttpResponse<InputStream> response = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200)
            throw new IllegalStateException("HTTP " + response.statusCode());
        Path temporary = DIRECTORY.resolve("server.jar.partial");
        try (InputStream source = response.body();
             OutputStream output = Files.newOutputStream(temporary)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] buffer = new byte[16384];
            long size = 0;
            int n;
            while ((n = source.read(buffer)) != -1) {
                size += n;
                if (size > 100_000_000)
                    throw new IllegalStateException("Слишком большой файл сервера");
                digest.update(buffer, 0, n);
                output.write(buffer, 0, n);
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(expectedSha1))
                throw new IllegalStateException("Не совпадает SHA-1 Minecraft server.jar");
        } catch (Exception ex) {
            Files.deleteIfExists(temporary);
            throw ex;
        }
        Files.move(temporary, jar, StandardCopyOption.REPLACE_EXISTING);
    }

    private static JsonObject getJson(URI url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(url)
                .timeout(Duration.ofSeconds(45)).GET().build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200)
            throw new IllegalStateException("Ошибка Mojang HTTP " + response.statusCode());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static URI safeMojangUri(String url) {
        URI uri = URI.create(url);
        String host = uri.getHost();
        if (!"https".equals(uri.getScheme()) || host == null ||
           !(host.equals("piston-meta.mojang.com")
            || host.equals("piston-data.mojang.com")
            || host.equals("launchermeta.mojang.com")
            || host.equals("launcher.mojang.com"))) {
            throw new IllegalArgumentException("Адрес загрузки не принадлежит Mojang");
        }
        return uri;
    }
}
