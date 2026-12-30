package dev.g64519957.directfriends.serverbutton;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.Util;

/** Adds a button to Multiplayer. It starts an actual independent dedicated server. */
public final class ServerButtonClient implements ClientModInitializer {
    @Override public void onInitializeClient() {
        ScreenEvents.AFTER_INIT.register((mc, screen, width, height) -> {
            if (!(screen instanceof JoinMultiplayerScreen)) return;
            Button button = Button.builder(Component.literal(ServerManager.buttonLabel()),
                b -> handlePress(mc, screen))
                .bounds(Math.max(5, width - 210), 6, 204, 20)
                .build();
            Button tunnel = Button.builder(Component.literal(TunnelManager.buttonLabel()),
                b -> handleTunnelPress(mc, screen))
                .bounds(Math.max(5, width - 210), 30, 204, 20).build();
            Button setup = Button.builder(Component.literal("DF: Настроить Playit"),
                b -> Util.getPlatform().openUri(TunnelManager.setupLink()))
                .bounds(Math.max(5, width - 210), 54, 204, 20).build();
            Screens.getButtons(screen).add(button);
            Screens.getButtons(screen).add(tunnel);
            Screens.getButtons(screen).add(setup);
            ScreenEvents.afterTick(screen).register(s2 -> {
                button.setMessage(Component.literal(ServerManager.buttonLabel()));
                tunnel.setMessage(Component.literal(TunnelManager.buttonLabel()));
            });
        });
    }

    private static void handlePress(Minecraft mc, Screen previous) {
        if (ServerManager.isBusy()) return;
        if (ServerManager.isRunning()) {
            mc.setScreen(new ConfirmScreen(approved -> {
                mc.setScreen(previous);
                if (approved) ServerManager.stop();
            }, Component.literal("Остановить Minecraft-сервер?"),
               Component.literal("Мир сохранится, но игроки отключатся.")));
            return;
        }
        if (!ServerManager.hasAcceptedEula()) {
            mc.setScreen(new ConfirmScreen(approved -> {
                mc.setScreen(previous);
                if (approved) ServerManager.start(true);
            }, Component.literal("Создать настоящий Minecraft-сервер?"),
               Component.literal("Подтверждаешь лицензию Minecraft EULA (minecraft.net/eula)?")));
        } else {
            ServerManager.start(false);
        }
    }
    private static void handleTunnelPress(Minecraft mc, Screen previous) {
        if (TunnelManager.isBusy()) return;
        if (TunnelManager.isRunning()) {
            TunnelManager.stop();
            return;
        }
        if (!TunnelManager.isInstalled()) {
            mc.setScreen(new ConfirmScreen(approved -> {
                mc.setScreen(previous);
                if (approved) TunnelManager.start();
            }, Component.literal("Скачать и запустить Playit.gg?"),
               Component.literal("Официальный агент v2.1.1 для бесплатного Minecraft Java туннеля.")));
        } else {
            TunnelManager.start();
        }
    }

}
