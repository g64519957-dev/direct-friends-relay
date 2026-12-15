package dev.g64519957.universalvoice;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Locale;

public final class UniversalVoiceClient implements ClientModInitializer {
    private final VoiceTransport voice = new VoiceTransport(this::message);
    private KeyMapping connectKey, talkKey, listenKey;
    private boolean enabled;
    private boolean listen = true;
    private VoiceConfig config;

    @Override
    public void onInitializeClient() {
        try {
            config = VoiceConfig.load();
        } catch (Exception ex) {
            System.err.println("[UniversalVoice] Config error: " + ex.getMessage());
        }
        KeyMapping.Category category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath("universalvoice", "controls"));
        connectKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.universalvoice.connect", InputConstants.Type.KEYSYM, InputConstants.KEY_F8, category));
        talkKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.universalvoice.talk", InputConstants.Type.KEYSYM, InputConstants.KEY_V, category));
        listenKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.universalvoice.playback", InputConstants.Type.KEYSYM, InputConstants.KEY_F9, category));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null || client.level == null) {
                if (enabled) {
                    enabled = false;
                    voice.disconnect();
                }
                return;
            }
            while (connectKey.consumeClick()) {
                if (enabled) {
                    enabled = false;
                    voice.disconnect();
                    message("Голосовой чат отключён");
                } else if (config == null) {
                    message("Проверь файл config/universal-voice.properties");
                } else {
                    try {
                        String serverAddress = client.getCurrentServer() == null
                                ? "singleplayer"
                                : client.getCurrentServer().ip.trim().toLowerCase(Locale.ROOT);
                        voice.connect(URI.create(config.relayUrl()), roomId(serverAddress, config.inviteSecret()));
                        enabled = true;
                    } catch (Exception e) {
                        message("Не удалось подключиться: " + e.getMessage());
                    }
                }
            }
            while (listenKey.consumeClick()) {
                listen = !listen;
                voice.setPlaybackEnabled(listen);
                message(listen ? "Слышимость включена" : "Слышимость отключена");
            }
            voice.setTalking(enabled && talkKey.isDown());
        });
    }

    static String roomId(String server, String secret) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(("UVC-v1\n" + server + "\n" + secret).getBytes(StandardCharsets.UTF_8));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
    }

    private void message(String text) {
        Minecraft client = Minecraft.getInstance();
        client.execute(() -> {
            if (client.player != null) {
                client.player.displayClientMessage(Component.literal("[Universal Voice] " + text), false);
            }
        });
    }
}
