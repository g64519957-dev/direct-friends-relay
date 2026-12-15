package dev.g64519957.universalvoice;

import net.fabricmc.loader.api.FabricLoader;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Properties;

public record VoiceConfig(String relayUrl, String inviteSecret) {
    public static final Path FILE = FabricLoader.getInstance().getConfigDir()
            .resolve("universal-voice.properties");

    public static VoiceConfig load() throws Exception {
        Properties p = new Properties();
        if (Files.exists(FILE)) {
            try (InputStream in = Files.newInputStream(FILE)) {
                p.load(in);
            }
        } else {
            Files.createDirectories(FILE.getParent());
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            p.setProperty("relayUrl", "wss://direct-friends-relay.onrender.com/voice");
            p.setProperty("inviteSecret", Base64.getUrlEncoder().withoutPadding().encodeToString(key));
            try (OutputStream out = Files.newOutputStream(FILE)) {
                p.store(out, "Share inviteSecret only with trusted friends; restart game after edits");
            }
        }
        String secret = p.getProperty("inviteSecret", "").trim();
        String url = p.getProperty("relayUrl", "").trim();
        if (!secret.matches("[A-Za-z0-9_-]{43}")) throw new IllegalArgumentException("Invalid inviteSecret");
        if (!url.startsWith("wss://") || !url.endsWith("/voice")) throw new IllegalArgumentException("Invalid relayUrl");
        return new VoiceConfig(url, secret);
    }
}
