package com.roften.avilixlogger.net;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.network.RegistryFriendlyByteBuf;

import java.util.Objects;
import java.util.regex.Pattern;

/** Bounded client-supplied metadata. A missing value belongs to the legacy report format. */
public record ClientLauncherInfo(String name, String version, Source source) {
    private static final int NAME_LENGTH = 48;
    private static final int VERSION_LENGTH = 32;
    private static final Pattern LABEL = Pattern.compile("[\\p{L}\\p{M}\\p{N} ._+()\\-]+");
    public static final ClientLauncherInfo UNKNOWN = new ClientLauncherInfo("", "", Source.UNKNOWN);

    public enum Source { UNKNOWN, LAUNCH_PROPERTIES, PARENT_PROCESS, GAME_DIRECTORY }

    public ClientLauncherInfo {
        Objects.requireNonNull(source);
        name = label(name, NAME_LENGTH);
        if (name.isEmpty() || source == Source.UNKNOWN) {
            name = "";
            source = Source.UNKNOWN;
        }
        version = source == Source.LAUNCH_PROPERTIES ? label(version, VERSION_LENGTH) : "";
    }

    private static String label(String value, int maximum) {
        if (value == null || value.length() > maximum) return "";
        value = value.strip();
        return LABEL.matcher(value).matches() ? value : "";
    }

    static void encode(RegistryFriendlyByteBuf buf, ClientLauncherInfo launcher) {
        buf.writeBoolean(launcher != null);
        if (launcher == null) return;
        buf.writeEnum(launcher.source());
        buf.writeUtf(launcher.name(), NAME_LENGTH);
        buf.writeUtf(launcher.version(), VERSION_LENGTH);
    }

    static ClientLauncherInfo decode(RegistryFriendlyByteBuf buf) {
        if (!buf.readBoolean()) return null;
        var source = buf.readEnum(Source.class);
        return new ClientLauncherInfo(buf.readUtf(NAME_LENGTH), buf.readUtf(VERSION_LENGTH), source);
    }

    public JsonObject toJson() {
        var json = new JsonObject();
        json.addProperty("name", name);
        json.addProperty("version", version);
        json.addProperty("source", source.name());
        return json;
    }

    public static ClientLauncherInfo fromJson(JsonElement value) {
        if (value == null || !value.isJsonObject()) return null;
        var json = value.getAsJsonObject();
        String sourceName = string(json, "source");
        for (Source source : Source.values()) {
            if (source.name().equals(sourceName)) {
                return new ClientLauncherInfo(string(json, "name"), string(json, "version"), source);
            }
        }
        return null;
    }

    private static String string(JsonObject json, String key) {
        var value = json.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : "";
    }

    public static String describe(ClientLauncherInfo launcher) {
        if (launcher == null) return "Лаунчер · нет данных в отчёте";
        if (launcher.source() == Source.UNKNOWN) return "Лаунчер · не определён";
        String release = launcher.version().isEmpty() ? "" : " " + launcher.version();
        return "Лаунчер · " + switch (launcher.source()) {
            case LAUNCH_PROPERTIES -> launcher.name() + release + " (по параметрам запуска)";
            case PARENT_PROCESS -> "вероятно " + launcher.name() + " (по процессу запуска)";
            case GAME_DIRECTORY -> "вероятно " + launcher.name() + " (по папке игры)";
            case UNKNOWN -> "не определён";
        };
    }
}
