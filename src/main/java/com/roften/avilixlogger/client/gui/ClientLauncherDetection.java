package com.roften.avilixlogger.client.gui;

import com.roften.avilixlogger.net.ClientLauncherInfo;
import com.roften.avilixlogger.net.ClientLauncherInfo.Source;

import java.nio.file.Path;
import java.util.Locale;

final class ClientLauncherDetection {
    private ClientLauncherDetection() {}

    static ClientLauncherInfo detect(Path gameDirectory) {
        var declared = declared(launcherProperty("minecraft.launcher.brand"), launcherProperty("minecraft.launcher.version"));
        return declared.source() == Source.LAUNCH_PROPERTIES ? declared : infer(parentExecutable(), gameDirectory);
    }

    static ClientLauncherInfo declared(String brand, String version) {
        return new ClientLauncherInfo(brand, version, Source.LAUNCH_PROPERTIES);
    }

    static ClientLauncherInfo infer(String executable, Path gameDirectory) {
        String process = executable.toLowerCase(Locale.ROOT);
        if (process.endsWith(".exe")) process = process.substring(0, process.length() - 4);
        String launcher = switch (process) {
            case "avilix", "avilixlauncher", "avilix-launcher" -> "Avilix";
            case "prismlauncher" -> "Prism Launcher";
            case "multimc" -> "MultiMC";
            case "atlauncher" -> "ATLauncher";
            default -> "";
        };
        if (!launcher.isEmpty()) return new ClientLauncherInfo(launcher, "", Source.PARENT_PROCESS);

        Path profiles = gameDirectory.normalize().getParent();
        if (profiles != null && profiles.getParent() != null
                && profiles.getFileName() != null && profiles.getParent().getFileName() != null
                && profiles.getFileName().toString().equalsIgnoreCase("game data")
                && profiles.getParent().getFileName().toString().equalsIgnoreCase("avilix")) {
            return new ClientLauncherInfo("Avilix", "", Source.GAME_DIRECTORY);
        }
        return ClientLauncherInfo.UNKNOWN;
    }

    private static String launcherProperty(String name) {
        try {
            return System.getProperty(name, "");
        } catch (SecurityException unavailable) {
            return "";
        }
    }

    private static String parentExecutable() {
        try {
            return ProcessHandle.current().parent().flatMap(process -> process.info().command())
                    .map(command -> Path.of(command).getFileName()).map(Path::toString).orElse("");
        } catch (SecurityException | IllegalArgumentException | UnsupportedOperationException unavailable) {
            return "";
        }
    }
}
