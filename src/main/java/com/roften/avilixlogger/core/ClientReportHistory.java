package com.roften.avilixlogger.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.roften.avilixlogger.net.ClientReportPayloads;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ClientReportHistory {
    private static final long RETENTION_MS = Duration.ofDays(7).toMillis();
    private static final int MAX_CHANGES = 2048;
    private static final int MAX_BASELINE_ITEMS = 1280;

    public enum Kind { MOD, PACK }
    public enum Type { ADDED, REMOVED, RETURNED, UPDATED }
    public record Item(Kind kind, String id) {}
    public record Version(String name, String hash) {
        private Version withKnownHash(Version previous) {
            if (previous != null && hash.isEmpty() && name.equals(previous.name)) return previous;
            return this;
        }
    }
    public record Change(long detectedAt, Item item, Type type, Version before, Version after) {}
    public record Page(String player, int total, boolean truncated, List<Change> changes) {}

    private ClientReportHistory() {}

    static void update(JsonObject payload, ClientReportPayloads.Report report, JsonObject previousPayload,
                       ClientReportPayloads.Report previousReport, long time) {
        Map<Item, Version> current = observed(report);
        if (previousPayload == null) return;
        Map<Item, Version> baseline = new LinkedHashMap<>();
        var previousBaseline = previousPayload.getAsJsonArray("comparison");
        if (previousBaseline == null) baseline.putAll(observed(previousReport));
        else for (JsonElement element : previousBaseline) {
            var entry = element.getAsJsonArray();
            baseline.put(item(entry, 0), version(entry.get(2)));
        }
        var changes = new ArrayList<>(changesSince(previousPayload, time));
        var lastTransition = new LinkedHashMap<Item, Type>();
        changes.forEach(change -> lastTransition.put(change.item, change.type));
        long droppedAt = previousPayload.has("historyDroppedMs") ? previousPayload.get("historyDroppedMs").getAsLong() : 0;
        for (var entry : current.entrySet()) {
            var key = entry.getKey();
            var value = entry.getValue();
            var previous = baseline.get(key);
            if (previous == null) {
                if (report.truncated() && baseline.size() >= MAX_BASELINE_ITEMS) {
                    droppedAt = time;
                    continue;
                }
                Type type = lastTransition.get(key) == Type.REMOVED ? Type.RETURNED : Type.ADDED;
                changes.add(new Change(time, key, type, null, value));
            } else if (!previous.name.equals(value.name)
                    || !previous.hash.isEmpty() && !value.hash.isEmpty() && !previous.hash.equals(value.hash)) {
                changes.add(new Change(time, key, Type.UPDATED, previous, value));
            }
            baseline.put(key, value.withKnownHash(previous));
        }
        if (!report.truncated()) {
            var iterator = baseline.entrySet().iterator();
            while (iterator.hasNext()) {
                var old = iterator.next();
                if (current.containsKey(old.getKey())) continue;
                changes.add(new Change(time, old.getKey(), Type.REMOVED, old.getValue(), null));
                iterator.remove();
            }
        }
        var entries = new JsonArray();
        // Keep observed data across truncated inventories; incomplete lists cannot prove removals.
        // Store the extra baseline only when it holds information absent from the current payload.
        if (!baseline.equals(current)) {
            baseline.forEach((key, value) -> {
                var entry = new JsonArray();
                addItem(entry, key);
                entry.add(jsonVersion(value));
                entries.add(entry);
            });
            payload.add("comparison", entries);
        }
        int from = Math.max(0, changes.size() - MAX_CHANGES);
        if (from != 0) droppedAt = Math.max(droppedAt, changes.get(from - 1).detectedAt);
        if (droppedAt > time - RETENTION_MS) payload.addProperty("historyDroppedMs", droppedAt);
        var history = new JsonArray();
        for (var change : changes.subList(from, changes.size())) {
            var entry = new JsonArray();
            entry.add(change.detectedAt);
            addItem(entry, change.item);
            entry.add(change.type.name());
            entry.add(jsonVersion(change.before));
            entry.add(jsonVersion(change.after));
            history.add(entry);
        }
        if (!history.isEmpty()) payload.add("history", history);
    }

    static Page page(String player, JsonObject payload, long now, int offset, int limit) {
        var changes = changesSince(payload, now);
        int start = Math.max(0, changes.size() - offset - limit);
        int end = Math.max(0, changes.size() - offset);
        boolean truncated = payload.has("historyDroppedMs") && payload.get("historyDroppedMs").getAsLong() > now - RETENTION_MS;
        return new Page(player, changes.size(), truncated, List.copyOf(changes.subList(start, end).reversed()));
    }

    private static List<Change> changesSince(JsonObject payload, long now) {
        var changes = new ArrayList<Change>();
        var history = payload.getAsJsonArray("history");
        if (history == null) return changes;
        for (JsonElement element : history) {
            var entry = element.getAsJsonArray();
            long time = entry.get(0).getAsLong();
            if (time > now - RETENTION_MS) changes.add(new Change(time, item(entry, 1),
                    Type.valueOf(entry.get(3).getAsString()), version(entry.get(4)), version(entry.get(5))));
        }
        return changes;
    }

    private static Map<Item, Version> observed(ClientReportPayloads.Report report) {
        var items = new LinkedHashMap<Item, Version>();
        report.mods().forEach(mod -> items.put(new Item(Kind.MOD, mod.id()), new Version(mod.version(), mod.sha256())));
        report.packs().forEach(pack -> items.put(new Item(Kind.PACK, pack),
                new Version("", report.packHashes().getOrDefault(pack, ""))));
        return items;
    }

    private static Item item(JsonArray entry, int index) {
        return new Item(Kind.valueOf(entry.get(index).getAsString()), entry.get(index + 1).getAsString());
    }

    private static void addItem(JsonArray entry, Item item) {
        entry.add(item.kind.name());
        entry.add(item.id);
    }

    private static Version version(JsonElement element) {
        if (element.isJsonNull()) return null;
        var fields = element.getAsJsonArray();
        return new Version(fields.get(0).getAsString(), fields.get(1).getAsString());
    }

    private static JsonElement jsonVersion(Version value) {
        if (value == null) return com.google.gson.JsonNull.INSTANCE;
        var fields = new JsonArray();
        fields.add(value.name);
        fields.add(value.hash);
        return fields;
    }
}
