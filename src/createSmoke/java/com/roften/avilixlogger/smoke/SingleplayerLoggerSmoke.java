package com.roften.avilixlogger.smoke;

import com.roften.avilixlogger.AvilixLoggerMod;
import com.roften.avilixlogger.core.CartAutomationHooks;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;

@EventBusSubscriber(modid = "avilixlogger", value = Dist.CLIENT)
public final class SingleplayerLoggerSmoke {
    private static final String INCOMPLETE_MARKER = "interrupted marker from an older Logger";
    private static Path data;

    private SingleplayerLoggerSmoke() {}

    static void start(Minecraft minecraft) throws IOException {
        String world = "logger-singleplayer-" + UUID.randomUUID();
        data = minecraft.gameDirectory.toPath().resolve("saves").resolve(world).resolve("data");
        Files.createDirectories(data);
        // Previously, this interrupted marker would make Logger abort world startup.
        Files.writeString(data.resolve("avilixlogger-capture.coverage.pending"), INCOMPLETE_MARKER);
        var settings = new LevelSettings(world, GameType.CREATIVE, false, Difficulty.PEACEFUL, true,
                new GameRules(), WorldDataConfiguration.DEFAULT);
        minecraft.createWorldOpenFlows().createFreshLevel(world, settings, new WorldOptions(0L, false, false),
                WorldPresets::createNormalWorldDimensions, new TitleScreen());
    }

    @SubscribeEvent
    public static void tick(ClientTickEvent.Post event) {
        if (data == null) return;
        var minecraft = Minecraft.getInstance();
        var server = minecraft.getSingleplayerServer();
        if (server == null || minecraft.player == null || minecraft.level == null) return;
        try {
            var commands = server.getCommands().getDispatcher().getRoot();
            if (commands.getChild("log") != null || commands.getChild("owner") != null)
                throw new AssertionError("Logger registered commands in the integrated server");
            boolean recoveryMixin = Arrays.stream(server.overworld().getClass().getInterfaces())
                    .anyMatch(type -> type.getSimpleName().equals("RecoveryEntityLevelAccessor"));
            if (recoveryMixin || CartAutomationHooks.installed())
                throw new AssertionError("Logger installed server hooks on the client");
            minecraft.level.disconnect();
            minecraft.disconnect(new TitleScreen());
            if (Files.exists(data.resolve("avilixlogger-capture.coverage"))
                    || Files.exists(data.resolve("avilixlogger_data.dat"))
                    || Files.exists(data.resolve("avilixlogger-recovery"))
                    || !INCOMPLETE_MARKER.equals(Files.readString(data.resolve("avilixlogger-capture.coverage.pending"))))
                throw new AssertionError("Logger touched server data in the integrated world");
            AvilixLoggerMod.LOGGER.info("LOGGER_SINGLEPLAYER_OK: loaded and closed world with an incomplete marker, no Logger commands, server hooks or world writes");
        } catch (Exception | AssertionError failure) {
            AvilixLoggerMod.LOGGER.error("LOGGER_SINGLEPLAYER_FAILED", failure);
        } finally {
            data = null;
            minecraft.stop();
        }
    }
}
