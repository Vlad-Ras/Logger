package com.roften.avilixlogger.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.roften.avilixlogger.AvilixLoggerMod;
import com.roften.avilixlogger.LoggerConfig;
import com.roften.avilixlogger.net.ClientLauncherInfo;
import com.roften.avilixlogger.net.ClientReportPayloads;

import net.minecraft.core.BlockPos;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * ClickHouse storage backend using the HTTP API.
 *
 * The optimized default schema is split by event domain instead of writing every event into one
 * generic table. This keeps hot GUI/rollback queries on narrow tables and avoids scanning a giant
 * compressed JSON blob for every filter. A previous unified ClickHouse table can optionally remain
 * readable, but MySQL is never read or migrated.
 */
public final class ClickHouseLogStorage implements HealthAwareLogStorage, BatchLogStorage {

    private enum TableKind {
        FEED("feed"),
        BLOCKS("blocks"),
        CONTAINERS("containers"),
        ENTITIES("entities"),
        ITEMS("items"),
        PLAYERS("players"),
        CHAT("chat"),
        COMPAT("compat"),
        LEGACY("legacy");

        final String suffix;
        TableKind(String suffix) { this.suffix = suffix; }
    }

    private static final ActionType[] ACTION_TYPES = ActionType.values();
    private static final EnumMap<ActionType, TableKind> ACTION_TABLE = new EnumMap<>(ActionType.class);
    static {
        map(TableKind.BLOCKS,
                ActionType.BLOCK_BREAK,
                ActionType.BLOCK_PLACE,
                ActionType.BLOCK_INTERACT,
                ActionType.BLOCK_USE,
                ActionType.BLOCK_ENTITY_NBT_CHANGE, ActionType.CLAIM_ACTION, ActionType.PROTECTION_CHANGE, ActionType.MACHINE_STATE_CHANGE);
        map(TableKind.CONTAINERS,
                ActionType.CONTAINER_OPEN,
                ActionType.CONTAINER_PUT,
                ActionType.CONTAINER_TAKE,
                ActionType.ENTITY_CONTAINER_OPEN,
                ActionType.ME_PUT,
                ActionType.ME_TAKE,
                ActionType.ME_UPGRADE_CHANGE,
                ActionType.ME_FILTER_CHANGE,
                ActionType.ME_SETTING_CHANGE,
                ActionType.ME_CELL_CHANGE, ActionType.ME_CRAFT_REQUEST, ActionType.ME_CRAFT_CANCEL, ActionType.ME_CRAFT_FINISH, ActionType.GUI_CHANGE, ActionType.MACHINE_CONTENT_CHANGE);
        map(TableKind.ENTITIES,
                ActionType.ENTITY_DEATH,
                ActionType.ENTITY_SPAWN,
                ActionType.ENTITY_MOUNT,
                ActionType.ENTITY_DISMOUNT,
                ActionType.ENTITY_INTERACT,
                ActionType.ENTITY_ATTACK, ActionType.WEAPON_KILL,
                ActionType.PROJECTILE_SHOOT,
                ActionType.PROJECTILE_HIT,
                ActionType.ENTITY_OWNER_SET, ActionType.ENTITY_EQUIPMENT_CHANGE, ActionType.PARTY_CHANGE, ActionType.EXPERIENCE_CHANGE);
        map(TableKind.ITEMS,
                ActionType.ITEM_DROP,
                ActionType.ITEM_PICKUP,
                ActionType.ITEM_CRAFT, ActionType.ITEM_TRANSFORM, ActionType.ITEM_GIFT, ActionType.ITEM_TRADE, ActionType.WEAPON_RELOAD,
                ActionType.ITEM_SMELT,
                ActionType.ITEM_USE,
                ActionType.ITEM_USE_START,
                ActionType.ITEM_USE_STOP,
                ActionType.ITEM_CONSUME);
        map(TableKind.PLAYERS,
                ActionType.PLAYER_DEATH, ActionType.PLAYER_KILL,
                ActionType.PLAYER_JOIN,
                ActionType.PLAYER_LEAVE,
                ActionType.PLAYER_DIMENSION_CHANGE,
                ActionType.PLAYER_RESPAWN,
                ActionType.GUI_OPEN);
        map(TableKind.CHAT,
                ActionType.CHAT_MESSAGE);
        map(TableKind.COMPAT,
                ActionType.PLANE_PLACE,
                ActionType.PLANE_REMOVE,
                ActionType.PLANE_MOUNT,
                ActionType.PLANE_PICKUP,
                ActionType.TRAIN_ASSEMBLE,
                ActionType.TRAIN_DISASSEMBLE,
                ActionType.TRAIN_SCHEDULE_TAKE,
                ActionType.TRAIN_CONTROL_START,
                ActionType.TRAIN_CONTROL_STOP,
                ActionType.TRAIN_SCHEDULE_PUT);
    }

    private static void map(TableKind kind, ActionType... types) {
        for (ActionType t : types) ACTION_TABLE.put(t, kind);
    }

    private String deliveryToken;
    private final Thread retentionWorker;
    private final String endpoint;
    private final String user;
    private final String password;
    private final String database;
    private final String legacyTable;
    private final String tablePrefix;
    private final boolean splitSchema;
    private final boolean readLegacyUnifiedTable;
    private volatile boolean legacyUnifiedTableReadable;
    private final boolean zstd;
    private final boolean useFeedTable;
    private final boolean storeRollbackDetails;
    private final boolean storeNonRollbackDetails;
    private final String detailMode;
    private final boolean addSkippingIndexes;
    private final Object clientReportSchemaLock = new Object();
    private final Object[] clientReportWriteLocks = java.util.stream.IntStream.range(0, 64)
            .mapToObj(index -> new Object()).toArray();
    private volatile boolean clientReportSchemaReady;

    public record ClientReport(String playerName, Instant receivedAt, ClientReportPayloads.Report report) {}

    private volatile boolean running = true;
    private volatile long written;
    private volatile long unhealthyUntilMs;
    private volatile Throwable lastFailure;
    private volatile boolean useActorNameLcFilter = true;
    private volatile boolean useSpatialHelperColumns = true;

    public ClickHouseLogStorage() {
        this.endpoint = normalizeHttpEndpoint(LoggerConfig.VALUES.clickHouseUrl.get());
        this.user = safeString(LoggerConfig.VALUES.clickHouseUser.get());
        this.password = safeString(LoggerConfig.VALUES.clickHousePassword.get());
        this.database = LoggerConfig.VALUES.clickHouseDatabase.get();
        this.legacyTable = LoggerConfig.VALUES.clickHouseTable.get();
        this.tablePrefix = sanitizePrefix(LoggerConfig.VALUES.clickHouseTablePrefix.get(), this.legacyTable);
        this.splitSchema = !"legacy".equalsIgnoreCase(safeString(LoggerConfig.VALUES.clickHouseSchemaMode.get()).trim());
        this.readLegacyUnifiedTable = LoggerConfig.VALUES.clickHouseReadLegacyUnifiedTable.get();
        this.legacyUnifiedTableReadable = this.readLegacyUnifiedTable;
        this.zstd = LoggerConfig.VALUES.clickHouseUseZstdCodec.get();
        this.useFeedTable = LoggerConfig.VALUES.clickHouseUseFeedTable.get();
        this.storeRollbackDetails = LoggerConfig.VALUES.clickHouseStoreRollbackDetails.get();
        this.storeNonRollbackDetails = LoggerConfig.VALUES.clickHouseStoreNonRollbackDetails.get();
        this.detailMode = safeString(LoggerConfig.VALUES.clickHouseDetailMode.get()).trim().toLowerCase(Locale.ROOT);
        this.addSkippingIndexes = LoggerConfig.VALUES.clickHouseAddSkippingIndexes.get();

        ensureSchema();
        initializeLegacyCompatibilityRead();
        ensureRetryDeduplication();
        AvilixLoggerMod.LOGGER.info("[AvilixLogger] ClickHouse connected. endpoint={}, database={}, schemaMode={}, feed={}, durable delivery=true",
                endpoint, database, splitSchema ? "split" : "legacy", useFeedTable);

        // Retention DDL is maintenance, not a prerequisite for reading/writing logs. On a large
        // table ClickHouse may need longer than the HTTP timeout to acknowledge MODIFY TTL even
        // though the core schema and normal queries are healthy. Keep it on its own daemon so a
        // slow ALTER cannot disable storage initialization or pause the insert writer.
        this.retentionWorker = new Thread(this::runRetentionMaintenance, "avilixlogger-clickhouse-retention");
        this.retentionWorker.setDaemon(true);

        this.retentionWorker.start();
    }

    @Override
    public boolean isLikelyAvailable() {
        return running && System.currentTimeMillis() >= unhealthyUntilMs;
    }

    @Override
    public String storageName() {
        return splitSchema ? (useFeedTable ? "ClickHouse(split+feed)" : "ClickHouse(split)") : "ClickHouse(legacy)";
    }

    private void markHealthy() {
        unhealthyUntilMs = 0L;
        lastFailure = null;
    }

    private void markUnhealthy(Throwable t) {
        lastFailure = t;
        long cooldown;
        try {
            cooldown = Math.max(1000L, LoggerConfig.VALUES.clickHouseHealthCooldownMs.get());
        } catch (Throwable ignored) {
            cooldown = 10_000L;
        }
        unhealthyUntilMs = System.currentTimeMillis() + cooldown;
    }

    String clientReportTable() {
        return quoteIdent(database) + "." + quoteIdent(tablePrefix + "_client_reports_latest");
    }

    private void ensureClientReportSchema() throws IOException {
        if (clientReportSchemaReady) return;
        synchronized (clientReportSchemaLock) {
            if (clientReportSchemaReady) return;
            String latest = clientReportTable();
            execute("CREATE TABLE IF NOT EXISTS " + latest + " ("
                    + "player_uuid UUID, player_name String, received_ms UInt64, payload String) "
                    + "ENGINE = ReplacingMergeTree(received_ms) ORDER BY player_uuid", timeoutSec());
            execute("ALTER TABLE " + latest + " ADD COLUMN IF NOT EXISTS history_payload String DEFAULT ''", timeoutSec());
            String legacy = quoteIdent(database) + "." + quoteIdent(tablePrefix + "_client_reports");
            if (execute("EXISTS TABLE " + legacy + " FORMAT TabSeparated", timeoutSec()).strip().equals("1")) {
                // Recover the latest row still on disk for each player, including after a partial migration.
                // New-format rows take precedence and keep the import idempotent on restart.
                execute("INSERT INTO " + latest + " (player_uuid, player_name, received_ms, payload) "
                        + "SELECT player_uuid, tupleElement(snapshot, 1), latest_ms, tupleElement(snapshot, 2) "
                        + "FROM (SELECT player_uuid, argMax(tuple(player_name, payload), received_ms) AS snapshot, "
                        + "max(received_ms) AS latest_ms FROM " + legacy
                        + " WHERE player_uuid NOT IN (SELECT player_uuid FROM " + latest + ") GROUP BY player_uuid)", timeoutSec());
            }
            clientReportSchemaReady = true;
        }
    }

    /** Snapshot and change history are acknowledged in one insert. Report workers serialize per player. */
    public void storeClientReport(UUID player, ClientReport snapshot) throws IOException {
        ensureClientReportSchema();
        var lock = clientReportWriteLocks[Math.floorMod(player.hashCode(), clientReportWriteLocks.length)];
        synchronized (lock) {
            var previous = readClientReportRow(player, null, true);
            long time = snapshot.receivedAt().toEpochMilli();
            // The same version is safe to retry after an uncertain ACK. A late hash result
            // from an earlier session must never replace a report from a later login.
            if (previous != null && getRequiredLong(previous, "received_ms") >= time) return;
            var history = new JsonObject();
            if (previous != null) {
                ClientReportHistory.update(history, snapshot.report(), decodeClientReportHistory(previous),
                        decodeClientReport(getString(previous, "payload")), time);
            }
            JsonObject row = new JsonObject();
            row.addProperty("player_uuid", player.toString());
            row.addProperty("player_name", snapshot.playerName());
            row.addProperty("received_ms", time);
            row.addProperty("payload", encodeClientReport(snapshot.report()));
            row.addProperty("history_payload", history.toString());
            execute("INSERT INTO " + clientReportTable()
                    + " SETTINGS async_insert=0 FORMAT JSONEachRow\n" + row + "\n", timeoutSec());
        }
    }

    /** The last confirmed report remains available while the player is offline. */
    public ClientReport findClientReport(UUID player, String nickname) throws IOException {
        var row = readClientReportRow(player, nickname, false);
        if (row == null) return null;
        return new ClientReport(getString(row, "player_name"), Instant.ofEpochMilli(getRequiredLong(row, "received_ms")),
                decodeClientReport(getString(row, "payload")));
    }

    public ClientReportHistory.Page findClientReportHistory(UUID player, String nickname, int page, int pageSize) throws IOException {
        var row = readClientReportRow(player, nickname, true);
        if (row == null) return null;
        return ClientReportHistory.page(getString(row, "player_name"), decodeClientReportHistory(row),
                System.currentTimeMillis(), (page - 1) * pageSize, pageSize);
    }

    private JsonObject readClientReportRow(UUID player, String nickname, boolean withHistory) throws IOException {
        ensureClientReportSchema();
        String match = player != null ? "player_uuid = toUUID(" + sqlString(player.toString()) + ")"
                : "lowerUTF8(player_name) = " + sqlString(nickname.toLowerCase(Locale.ROOT));
        String cols = withHistory ? "player_name, received_ms, payload, history_payload" : "player_name, received_ms, payload";
        String response = execute("SELECT " + cols + " FROM " + clientReportTable()
                + " FINAL WHERE " + match + " ORDER BY received_ms DESC LIMIT 1"
                + " SETTINGS optimize_move_to_prewhere_if_final = 0 FORMAT JSONEachRow", timeoutSec());
        return response.isBlank() ? null : JsonParser.parseString(response).getAsJsonObject();
    }

    private static JsonObject decodeClientReportHistory(JsonObject row) {
        String history = getString(row, "history_payload");
        if (history.isEmpty()) return new JsonObject();
        if (history.length() > 2 * 1024 * 1024) throw new IllegalArgumentException("Stored client report history exceeds its size limit");
        return JsonParser.parseString(history).getAsJsonObject();
    }

    private static String encodeClientReport(ClientReportPayloads.Report report) {
        JsonObject payload = new JsonObject();
        JsonArray mods = new JsonArray(report.mods().size());
        for (var mod : report.mods()) {
            JsonArray fields = new JsonArray(4);
            fields.add(mod.id());
            fields.add(mod.version());
            if (!mod.displayName().equals(mod.id()) || !mod.sha256().isEmpty()) fields.add(mod.displayName());
            if (!mod.sha256().isEmpty()) fields.add(mod.sha256());
            mods.add(fields);
        }
        JsonArray packs = new JsonArray(report.packs().size());
        report.packs().forEach(packs::add);
        payload.add("mods", mods);
        payload.add("packs", packs);
        if (!report.packHashes().isEmpty()) {
            var hashes = new JsonObject();
            report.packHashes().forEach(hashes::addProperty);
            payload.add("packHashes", hashes);
        }
        payload.addProperty("truncated", report.truncated());
        if (report.launcher() != null) payload.add("launcher", report.launcher().toJson());
        return payload.toString();
    }

    private static ClientReportPayloads.Report decodeClientReport(String payload) {
        if (payload.length() > 128 * 1024) throw new IllegalArgumentException("Stored client report exceeds the size limit");
        JsonObject json = JsonParser.parseString(payload).getAsJsonObject();
        JsonArray storedMods = json.getAsJsonArray("mods");
        JsonArray storedPacks = json.getAsJsonArray("packs");
        if (storedMods.size() > 512 || storedPacks.size() > 128) {
            throw new IllegalArgumentException("Stored client report has too many entries");
        }
        var mods = new ArrayList<ClientReportPayloads.Mod>(storedMods.size());
        for (var entry : storedMods) {
            var fields = entry.getAsJsonArray();
            String displayName = fields.size() > 2 && !fields.get(2).isJsonNull() ? fields.get(2).getAsString() : "";
            String hash = fields.size() > 3 && !fields.get(3).isJsonNull() ? fields.get(3).getAsString() : "";
            mods.add(new ClientReportPayloads.Mod(fields.get(0).getAsString(), fields.get(1).getAsString(), displayName, hash));
        }
        var packs = new ArrayList<String>(storedPacks.size());
        for (var pack : storedPacks) packs.add(pack.getAsString());
        var hashes = new java.util.HashMap<String, String>();
        var storedHashes = json.getAsJsonObject("packHashes");
        if (storedHashes != null) {
            for (String pack : packs) {
                var hash = storedHashes.get(pack);
                if (hash != null && hash.isJsonPrimitive()) hashes.put(pack, hash.getAsString());
            }
        }
        // Stored/enriched reports are not serverbound packets. Preserve their complete inventory;
        // legacy viewers are limited only when sending the negotiated v4 response.
        return new ClientReportPayloads.Report(0, mods, packs, json.get("truncated").getAsBoolean(), hashes,
                ClientLauncherInfo.fromJson(json.get("launcher")));
    }

    private void ensureSchema() {
        String db = quoteIdent(database);
        try {
            execute("CREATE DATABASE IF NOT EXISTS " + db, timeoutSec());
            if (splitSchema) {
                if (useFeedTable) ensureFeedTable();
                for (TableKind kind : splitKinds()) ensureSplitTable(kind);
                ensureSplitSchemaCompatibility();
                if (addSkippingIndexes) ensureSkippingIndexes();
                AvilixLoggerMod.LOGGER.info("[AvilixLogger] ClickHouse split+feed schema ready. DB={}, prefix={}, feed={}, detailMode={}", database, tablePrefix, useFeedTable, detailMode);
            } else {
                ensureLegacyTable();
                AvilixLoggerMod.LOGGER.info("[AvilixLogger] ClickHouse legacy unified schema ready. DB={}, table={}", database, legacyTable);
            }
            markHealthy();
        } catch (Throwable e) {
            markUnhealthy(e);
            AvilixLoggerMod.LOGGER.error("[AvilixLogger] Failed to ensure ClickHouse schema via HTTP", e);
            throw new RuntimeException(e);
        }
    }

    private void ensureLegacyTable() throws IOException {
        String ttl = ttlClause("ts_ms", LoggerConfig.VALUES.keepDays.get());
        execute("CREATE TABLE IF NOT EXISTS " + qualifiedLegacyTable() + " (" +
                "id UInt64," +
                "ts_ms UInt64," +
                "dim LowCardinality(String)," +
                "x Int32," +
                "y Int32," +
                "z Int32," +
                "action UInt16," +
                "actor_name LowCardinality(String)," +
                "actor_uuid String," +
                "data String" + largeCodec() +
                ") ENGINE = MergeTree " +
                "PARTITION BY toYYYYMM(toDateTime(intDiv(ts_ms, 1000))) " +
                "ORDER BY (dim, action, actor_name, ts_ms, id)" + ttl +
                " SETTINGS index_granularity = 8192", timeoutSec());
    }


    private void ensureFeedTable() throws IOException {
        String table = qualifiedFeedTable();
        String ttl = ttlClause("ts_ms", retentionDaysFor(TableKind.FEED));
        String codec = largeCodec();
        execute("CREATE TABLE IF NOT EXISTS " + table + " (" +
                "id UInt64," +
                "ts_ms UInt64," +
                "dim LowCardinality(String)," +
                "x Int32," +
                "y Int32," +
                "z Int32," +
                "chunk_x Int32," +
                "chunk_z Int32," +
                "region_x Int32," +
                "region_z Int32," +
                "action UInt16," +
                "category LowCardinality(String)," +
                "actor_name LowCardinality(String)," +
                "actor_name_lc LowCardinality(String)," +
                "actor_uuid String," +
                "target_kind LowCardinality(String)," +
                "target_id String," +
                "item_count Int32," +
                "source LowCardinality(String)," +
                "short_text String" + codec + "," +
                "extra String" + codec + "," +
                "has_details UInt8," +
                "source_table LowCardinality(String)," +
                "source_id UInt64" +
                ") ENGINE = MergeTree " +
                "PARTITION BY toYYYYMM(toDateTime(intDiv(ts_ms, 1000))) " +
                "ORDER BY (dim, region_x, region_z, chunk_x, chunk_z, action, ts_ms, id)" + ttl +
                " SETTINGS index_granularity = 8192", timeoutSec());
    }

    private void ensureSplitTable(TableKind kind) throws IOException {
        String table = qualifiedSplitTable(kind);
        String ttl = ttlClause("ts_ms", retentionDaysFor(kind));
        String cols = switch (kind) {
            case BLOCKS -> commonColumns() +
                    ", block_before String" + largeCodec() +
                    ", be_before String" + largeCodec() +
                    ", block_after String" + largeCodec() +
                    ", be_after String" + largeCodec() +
                    ", container_slots_before String" + largeCodec() +
                    ", container_slots_after String" + largeCodec() +
                    ", player_inv_before String" + largeCodec() +
                    ", player_inv_after String" + largeCodec();
            case CONTAINERS -> commonColumns() +
                    ", block_before String" + largeCodec() +
                    ", be_before String" + largeCodec() +
                    ", block_after String" + largeCodec() +
                    ", be_after String" + largeCodec() +
                    ", entity_type LowCardinality(String)" +
                    ", entity_uuid String" +
                    ", item_stack String" + largeCodec() +
                    ", count Int32" +
                    ", container_slots_before String" + largeCodec() +
                    ", container_slots_after String" + largeCodec();
            case ENTITIES -> commonColumns() +
                    ", block_before String" + largeCodec() +
                    ", be_before String" + largeCodec() +
                    ", block_after String" + largeCodec() +
                    ", be_after String" + largeCodec() +
                    ", entity_type LowCardinality(String)" +
                    ", entity_uuid String" +
                    ", entity_nbt String" + largeCodec() +
                    ", item_stack String" + largeCodec() +
                    ", count Int32";
            case ITEMS -> commonColumns() +
                    ", block_before String" + largeCodec() +
                    ", be_before String" + largeCodec() +
                    ", block_after String" + largeCodec() +
                    ", be_after String" + largeCodec() +
                    ", item_stack String" + largeCodec() +
                    ", count Int32" +
                    ", player_inv_before String" + largeCodec() +
                    ", player_inv_after String" + largeCodec();
            case PLAYERS -> commonColumns() +
                    ", block_before String" + largeCodec() +
                    ", be_before String" + largeCodec() +
                    ", block_after String" + largeCodec() +
                    ", be_after String" + largeCodec() +
                    ", entity_uuid String" +
                    ", entity_nbt String" + largeCodec() +
                    ", player_inv_before String" + largeCodec() +
                    ", player_inv_after String" + largeCodec();
            case CHAT -> commonColumns() +
                    ", message String" + largeCodec();
            case COMPAT -> commonColumns() +
                    ", block_before String" + largeCodec() +
                    ", be_before String" + largeCodec() +
                    ", block_after String" + largeCodec() +
                    ", be_after String" + largeCodec() +
                    ", entity_type LowCardinality(String)" +
                    ", entity_uuid String" +
                    ", entity_nbt String" + largeCodec() +
                    ", item_stack String" + largeCodec() +
                    ", count Int32" +
                    ", player_inv_before String" + largeCodec() +
                    ", player_inv_after String" + largeCodec() +
                    ", container_slots_before String" + largeCodec() +
                    ", container_slots_after String" + largeCodec();
            default -> throw new IllegalArgumentException("Unexpected table kind: " + kind);
        };

        String orderBy = switch (kind) {
            case BLOCKS, CONTAINERS -> "(dim, region_x, region_z, chunk_x, chunk_z, action, ts_ms, id)";
            case CHAT -> "(dim, actor_name_lc, ts_ms, id)";
            default -> "(dim, action, actor_name_lc, ts_ms, id)";
        };

        execute("CREATE TABLE IF NOT EXISTS " + table + " (" + cols + ") ENGINE = MergeTree " +
                "PARTITION BY toYYYYMM(toDateTime(intDiv(ts_ms, 1000))) " +
                "ORDER BY " + orderBy + ttl +
                " SETTINGS index_granularity = 8192", timeoutSec());
    }

    /**
     * Older split-schema builds created a subset of the columns used by the current reader.
     * CREATE TABLE IF NOT EXISTS does not evolve those tables, so a WORLD/player lookup could be
     * killed by a single missing column inside the UNION and the GUI would simply show no rows.
     *
     * Keep these ALTERs best-effort: logging must continue even if a ClickHouse version rejects a
     * codec/default expression. Runtime query code also avoids relying on actor_name_lc directly.
     */
    private void ensureSplitSchemaCompatibility() {
        if (useFeedTable) {
            String feed = qualifiedFeedTable();
            addCommonCompatColumns(feed);
            tryExecute("ALTER TABLE " + feed + " ADD COLUMN IF NOT EXISTS category LowCardinality(String) DEFAULT ''");
            tryExecute("ALTER TABLE " + feed + " ADD COLUMN IF NOT EXISTS target_kind LowCardinality(String) DEFAULT ''");
            tryExecute("ALTER TABLE " + feed + " ADD COLUMN IF NOT EXISTS target_id String DEFAULT ''" + largeCodec());
            tryExecute("ALTER TABLE " + feed + " ADD COLUMN IF NOT EXISTS item_count Int32 DEFAULT 0");
            tryExecute("ALTER TABLE " + feed + " ADD COLUMN IF NOT EXISTS short_text String DEFAULT ''" + largeCodec());
            tryExecute("ALTER TABLE " + feed + " ADD COLUMN IF NOT EXISTS has_details UInt8 DEFAULT 0");
            tryExecute("ALTER TABLE " + feed + " ADD COLUMN IF NOT EXISTS source_table LowCardinality(String) DEFAULT ''");
            tryExecute("ALTER TABLE " + feed + " ADD COLUMN IF NOT EXISTS source_id UInt64 DEFAULT id");
        }

        for (TableKind kind : splitKinds()) {
            String table = qualifiedSplitTable(kind);
            addCommonCompatColumns(table);
            if(kind==TableKind.ENTITIES || kind==TableKind.ITEMS || kind==TableKind.PLAYERS)
                addBlockCompatColumns(table);
            switch (kind) {
                case BLOCKS -> {
                    addBlockCompatColumns(table);addContainerCompatColumns(table);addPlayerInventoryCompatColumns(table);
                }
                case CONTAINERS -> {
                    addBlockCompatColumns(table);
                    addEntityCompatColumns(table, false);
                    addItemCompatColumns(table);
                    addContainerCompatColumns(table);
                }
                case ENTITIES -> {
                    addEntityCompatColumns(table, true);
                    addItemCompatColumns(table);
                }
                case ITEMS -> {
                    addItemCompatColumns(table);
                    addPlayerInventoryCompatColumns(table);
                }
                case PLAYERS -> {
                    tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS entity_uuid String DEFAULT ''");
                    tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS entity_nbt String DEFAULT ''" + largeCodec());
                    addPlayerInventoryCompatColumns(table);
                }
                case CHAT -> tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS message String DEFAULT ''" + largeCodec());
                case COMPAT -> {
                    addBlockCompatColumns(table);
                    addEntityCompatColumns(table, true);
                    addItemCompatColumns(table);
                    addPlayerInventoryCompatColumns(table);
                    addContainerCompatColumns(table);
                }
                default -> {}
            }
        }
    }

    private void addCommonCompatColumns(String table) {
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS chunk_x Int32 DEFAULT intDiv(x, 16)");
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS chunk_z Int32 DEFAULT intDiv(z, 16)");
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS region_x Int32 DEFAULT intDiv(x, 512)");
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS region_z Int32 DEFAULT intDiv(z, 512)");
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS actor_name_lc LowCardinality(String) DEFAULT lowerUTF8(actor_name)");
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS source LowCardinality(String) DEFAULT ''");
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS extra String DEFAULT ''" + largeCodec());
    }

    private void addBlockCompatColumns(String table) {
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS block_before String DEFAULT ''" + largeCodec());
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS be_before String DEFAULT ''" + largeCodec());
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS block_after String DEFAULT ''" + largeCodec());
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS be_after String DEFAULT ''" + largeCodec());
    }

    private void addEntityCompatColumns(String table, boolean includeNbt) {
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS entity_type LowCardinality(String) DEFAULT ''");
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS entity_uuid String DEFAULT ''");
        if (includeNbt) tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS entity_nbt String DEFAULT ''" + largeCodec());
    }

    private void addItemCompatColumns(String table) {
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS item_stack String DEFAULT ''" + largeCodec());
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS count Int32 DEFAULT 0");
    }

    private void addPlayerInventoryCompatColumns(String table) {
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS player_inv_before String DEFAULT ''" + largeCodec());
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS player_inv_after String DEFAULT ''" + largeCodec());
    }

    private void addContainerCompatColumns(String table) {
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS container_slots_before String DEFAULT ''" + largeCodec());
        tryExecute("ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS container_slots_after String DEFAULT ''" + largeCodec());
    }

    private String commonColumns() {
        return "id UInt64," +
                "ts_ms UInt64," +
                "dim LowCardinality(String)," +
                "x Int32," +
                "y Int32," +
                "z Int32," +
                "chunk_x Int32," +
                "chunk_z Int32," +
                "region_x Int32," +
                "region_z Int32," +
                "action UInt16," +
                "actor_name LowCardinality(String)," +
                "actor_name_lc LowCardinality(String)," +
                "actor_uuid String," +
                "source LowCardinality(String)," +
                "extra String" + largeCodec();
    }

    private String ttlClause(String column, int keepDays) {
        if (keepDays <= 0) return "";
        return " TTL toDateTime(intDiv(" + column + ", 1000)) + INTERVAL " + keepDays + " DAY";
    }

    private int retentionDaysFor(TableKind kind) {
        int general = LoggerConfig.VALUES.keepDays.get();
        if (kind == TableKind.FEED) {
            int v = LoggerConfig.VALUES.clickHouseFeedKeepDays.get();
            return v > 0 ? v : general;
        }
        if (kind == TableKind.CHAT) {
            int v = LoggerConfig.VALUES.clickHouseChatKeepDays.get();
            if (v > 0) return v;
        }
        if (kind == TableKind.COMPAT) {
            int v = LoggerConfig.VALUES.clickHouseCompatKeepDays.get();
            if (v > 0) return v;
        }
        int detail = LoggerConfig.VALUES.clickHouseDetailKeepDays.get();
        return detail > 0 ? detail : general;
    }

    private String largeCodec() {
        return zstd ? " CODEC(ZSTD(3))" : "";
    }

    @Override
    public void append(LogEntry entry) {
        if (entry == null) return;
        LogIdGenerator.ensure(entry);
        try { appendBatch("single-" + entry.id, List.of(entry)); }
        catch (IOException error) { throw new IllegalStateException("ClickHouse insert failed", error); }
    }

    @Override
    public synchronized void appendBatch(String token, List<LogEntry> entries) throws IOException {
        if (!running) throw new IOException("ClickHouse storage is stopped");
        for (LogEntry entry : entries) LogIdGenerator.ensure(entry);
        deliveryToken = token;
        try {
            insertBatch(entries);
            written += entries.size();
        } catch (IOException failure) {
            markUnhealthy(failure);
            throw failure;
        } finally { deliveryToken = null; }
    }

    private void ensureRetryDeduplication() {
        ArrayList<String> tables = new ArrayList<>();
        if (splitSchema) {
            if (useFeedTable) tables.add(qualifiedFeedTable());
            for (TableKind kind : splitKinds()) tables.add(qualifiedSplitTable(kind));
        } else tables.add(qualifiedLegacyTable());
        try {
            for (String table : tables) execute("ALTER TABLE " + table
                    + " MODIFY SETTING non_replicated_deduplication_window = 1024", timeoutSec());
        } catch (IOException error) {
            throw new IllegalStateException("Cannot enable retry deduplication; queued journal is retained", error);
        }
    }

    private void runRetentionMaintenance() {
        final long successIntervalMs = 24L * 60L * 60_000L;
        final long retryIntervalMs = 5L * 60_000L;
        long waitMs = 0L;

        while (running) {
            if (waitMs > 0L) {
                try {
                    Thread.sleep(waitMs);
                } catch (InterruptedException ignored) {
                    if (!running) return;
                }
            }
            if (!running) return;

            boolean reportsReady = true;
            try {
                // Copy old reports during storage startup, while the old table may still have the rows.
                if (LoggerConfig.VALUES.clientAuditEnabled.get()) ensureClientReportSchema();
            } catch (IOException | RuntimeException e) {
                reportsReady = false;
                AvilixLoggerMod.LOGGER.warn("[AvilixLogger] ClickHouse client report migration will retry: {}", rootMessage(e));
            }
            try {
                // Native TTL cleanup is asynchronous inside ClickHouse. A timeout here must not
                // mark normal inserts/queries unhealthy: ClickHouse can still be fully usable.
                ensureRetentionPolicies();
                AvilixLoggerMod.LOGGER.info("[AvilixLogger] ClickHouse TTL policies synchronized.");
                waitMs = reportsReady ? successIntervalMs : retryIntervalMs;
            } catch (Throwable e) {
                AvilixLoggerMod.LOGGER.warn(
                        "[AvilixLogger] ClickHouse TTL synchronization timed out/failed; logging remains active and TTL will retry in 5 minutes: {}",
                        rootMessage(e));
                waitMs = retryIntervalMs;
            }
        }
    }

    private void ensureRetentionPolicies() {
        if (splitSchema) {
            if (useFeedTable) syncTableTtl(qualifiedFeedTable(), retentionDaysFor(TableKind.FEED));
            for (TableKind kind : splitKinds()) syncTableTtl(qualifiedSplitTable(kind), retentionDaysFor(kind));
        } else {
            syncTableTtl(qualifiedLegacyTable(), LoggerConfig.VALUES.keepDays.get());
        }
    }

    private void syncTableTtl(String table, int keepDays) {
        String sql = keepDays <= 0
                ? "ALTER TABLE " + table + " REMOVE TTL"
                : "ALTER TABLE " + table + " MODIFY TTL toDateTime(intDiv(ts_ms, 1000)) + INTERVAL " + keepDays + " DAY";
        try {
            execute(sql, timeoutSec());
        } catch (IOException error) {
            throw new IllegalStateException("Failed to synchronize ClickHouse TTL for " + table, error);
        }
    }

    private void insertBatch(List<LogEntry> batch) throws IOException {
        List<LogEntry> toWrite = coalesceBatch(batch);
        if (toWrite == null || toWrite.isEmpty()) return;

        if (!splitSchema) {
            insertLegacyBatch(toWrite);
            markHealthy();
            return;
        }

        if (useFeedTable) {
            insertFeedBatch(toWrite);
        }

        EnumMap<TableKind, ArrayList<LogEntry>> byTable = new EnumMap<>(TableKind.class);
        for (LogEntry e : toWrite) {
            if (!shouldStoreDetails(e)) continue;
            TableKind kind = tableFor(e);
            byTable.computeIfAbsent(kind, k -> new ArrayList<>()).add(e);
        }

        for (Map.Entry<TableKind, ArrayList<LogEntry>> en : byTable.entrySet()) {
            insertSplitBatch(en.getKey(), en.getValue());
        }
        markHealthy();
    }

    private void insertLegacyBatch(List<LogEntry> batch) throws IOException {
        StringBuilder body = new StringBuilder(Math.max(4096, batch.size() * 256));
        body.append("INSERT INTO ").append(qualifiedLegacyTable()).append(" FORMAT JSONEachRow\n");
        for (LogEntry e : batch) {
            LogIdGenerator.ensure(e);
            JsonObject o = new JsonObject();
            o.addProperty("id", e.id);
            o.addProperty("ts_ms", Math.max(0L, e.ts));
            o.addProperty("dim", safeString(e.dim));
            o.addProperty("x", e.x);
            o.addProperty("y", e.y);
            o.addProperty("z", e.z);
            o.addProperty("action", e.type == null ? 0 : e.type.ordinal());
            o.addProperty("actor_name", safeString(e.actorName));
            o.addProperty("actor_uuid", e.actorUuid == null ? "" : e.actorUuid.toString());
            o.addProperty("data", Base64.getEncoder().encodeToString(GzipJson.toGzippedJsonBytes(e)));
            body.append(GzipJson.GSON.toJson(o)).append('\n');
        }
        execute(body.toString(), timeoutSec(), false, true, true);
    }


    private void insertFeedBatch(List<LogEntry> batch) throws IOException {
        if (batch == null || batch.isEmpty()) return;
        StringBuilder body = new StringBuilder(Math.max(4096, batch.size() * 384));
        body.append("INSERT INTO ").append(qualifiedFeedTable()).append(" FORMAT JSONEachRow\n");
        for (LogEntry e : batch) {
            LogIdGenerator.ensure(e);
            TableKind kind = tableFor(e);
            TargetInfo target = targetInfo(e);
            JsonObject o = new JsonObject();
            o.addProperty("id", e.id);
            o.addProperty("ts_ms", Math.max(0L, e.ts));
            o.addProperty("dim", safeString(e.dim));
            o.addProperty("x", e.x);
            o.addProperty("y", e.y);
            o.addProperty("z", e.z);
            o.addProperty("chunk_x", floorDiv(e.x, 16));
            o.addProperty("chunk_z", floorDiv(e.z, 16));
            o.addProperty("region_x", floorDiv(e.x, 512));
            o.addProperty("region_z", floorDiv(e.z, 512));
            o.addProperty("action", e.type == null ? 0 : e.type.ordinal());
            o.addProperty("category", kind.suffix);
            o.addProperty("actor_name", safeString(e.actorName));
            o.addProperty("actor_name_lc", safeString(e.actorName).toLowerCase(Locale.ROOT));
            o.addProperty("actor_uuid", e.actorUuid == null ? "" : e.actorUuid.toString());
            o.addProperty("target_kind", target.kind);
            o.addProperty("target_id", target.id);
            o.addProperty("item_count", e.count);
            o.addProperty("source", safeString(e.source));
            o.addProperty("short_text", target.shortText);
            o.addProperty("extra", EntityLogIdentity.storageExtra(e,feedExtra(e)));
            o.addProperty("has_details", shouldStoreDetails(e) ? 1 : 0);
            o.addProperty("source_table", kind.suffix);
            o.addProperty("source_id", e.id);
            body.append(GzipJson.GSON.toJson(o)).append('\n');
        }
        execute(body.toString(), timeoutSec(), false, true, true);
    }

    private boolean shouldStoreDetails(LogEntry e) {
        if (e == null) return false;
        if(e.type==ActionType.PLAYER_DEATH||e.type==ActionType.PLAYER_KILL)return true;
        if(e.type==ActionType.CAPTURE_GAP||e.type==ActionType.LOGGER_DIAGNOSTIC)return true;
        if(PlayerBlockTransfer.encoded(e))return true;
        if((e.type==ActionType.CONTAINER_PUT||e.type==ActionType.CONTAINER_TAKE)&&e.extra!=null&&e.extra.startsWith("container slot ")&&e.beAfter!=null)return true;
        if (e.source != null && (e.source.startsWith("mod:corpse:") || e.source.startsWith("mod:accessories:"))) return true;
        if (e.source != null && (e.source.startsWith("mod:ftbteams:") || e.source.startsWith("mod:openpartiesandclaims:"))) return true;
        if (e.type == ActionType.MACHINE_STATE_CHANGE || e.type == ActionType.MACHINE_CONTENT_CHANGE) return true;
        if(e.source!=null&&(e.source.startsWith("mod:create_enchantment_industry:")||e.source.startsWith("mod:createdieselgenerators:")))return true;
        // Optional equipment/corpse/claim receipts lose their meaning without exact evidence.
        if (e.type == ActionType.ENTITY_EQUIPMENT_CHANGE && e.beBefore != null && e.beAfter != null) return true;
        if (e.type == ActionType.CORPSE_CONTENT_CHANGE && e.beBefore != null && e.beAfter != null
                && e.playerInvBefore != null && e.playerInvAfter != null) return true;
        if (e.type == ActionType.CLAIM_ACTION && e.beAfter != null) return true;
        if (Ae2CraftingDetails.summary(e) != null && e.beAfter != null) return true;
        if ((e.type==ActionType.ITEM_GIFT||e.type==ActionType.ITEM_TRADE)&&e.beAfter!=null)return true;
        // Conversion inventory states are the meaning of the transaction, although audit-only.
        if(e.type==ActionType.ITEM_TRANSFORM&&e.playerInvBefore!=null&&e.playerInvAfter!=null)return true;
        // The exact ME resource key is the transaction evidence, including fluid components.
        if ((e.type==ActionType.ME_PUT || e.type==ActionType.ME_TAKE) && e.beAfter!=null && Ae2TransferDetails.summary(e)!=null) return true;
        // Both sides define the actual filter/upgrade/cell/setting change, even in minimal mode.
        if (Ae2ConfigurationDetails.structured(e) && e.beBefore!=null && e.beAfter!=null) return true;
        // Historical weapon positions must survive non-rollback detail pruning.
        if(e.source!=null && e.source.startsWith("mod:scguns:") && e.beAfter!=null)return true;
        // The before/after values are the meaning of a settings event, even though it is audit-only.
        if(e.type==ActionType.GUI_CHANGE && e.beBefore!=null && e.beAfter!=null)return true;
        if ("full".equals(detailMode) || "debug".equals(detailMode)) return true;
        if ("minimal".equals(detailMode)) return isRollbackCritical(e) && storeRollbackDetails;
        if (isRollbackCritical(e)) return storeRollbackDetails;
        return storeNonRollbackDetails;
    }

    private static boolean isRollbackCritical(LogEntry e) {
        if (e == null || e.type == null) return false;
        // Successful state mutations (wrenches, levers, mod settings) are restorable.
        // Observation-only interactions with just an after snapshot remain optional.
        if (e.type == ActionType.BLOCK_INTERACT && e.blockBefore != null && e.blockAfter != null) return true;
        if (e.type.name().startsWith("CART_") || e.type.name().startsWith("BACKPACK_")) return true;
        return switch (e.type) {
            case BLOCK_BREAK, BLOCK_PLACE, BLOCK_ENTITY_NBT_CHANGE,
                 CONTAINER_PUT, CONTAINER_TAKE,
                 ITEM_DROP, ITEM_PICKUP,
                 ENTITY_DEATH, ENTITY_SPAWN,
                 PLANE_PLACE, PLANE_REMOVE, PLANE_PICKUP,
                 TRAIN_ASSEMBLE, TRAIN_DISASSEMBLE, CREATE_DEPLOYER_ACTION -> true;
            default -> false;
        };
    }

    private static String feedExtra(LogEntry e) {
        if (e == null) return "";
        if (e.type == ActionType.CHAT_MESSAGE || e.type==ActionType.PLAYER_DEATH || e.type==ActionType.PLAYER_KILL) return safeString(e.extra);
        String extra=safeString(e.extra);
        if(extra.length()>512)extra=extra.substring(0,512);
        return Boolean.TRUE.equals(e.fullSnapshot)?extra+"; full_snapshot=1":extra;
    }

    private void insertSplitBatch(TableKind kind, List<LogEntry> batch) throws IOException {
        if (batch == null || batch.isEmpty()) return;
        StringBuilder body = new StringBuilder(Math.max(4096, batch.size() * 512));
        body.append("INSERT INTO ").append(qualifiedSplitTable(kind)).append(" FORMAT JSONEachRow\n");
        for (LogEntry e : batch) {
            LogIdGenerator.ensure(e);
            JsonObject o = baseJson(e);
            switch (kind) {
                case BLOCKS -> {addBlock(o, e);addContainer(o, e);addPlayerInventory(o, e);}
                case CONTAINERS -> { addBlock(o, e); addEntity(o, e, false); addItem(o, e); addContainer(o, e); }
                case ENTITIES -> { addBlock(o,e); addEntity(o, e, true); addItem(o, e); }
                case ITEMS -> { addBlock(o,e); addItem(o, e); addPlayerInventory(o, e); }
                case PLAYERS -> { addBlock(o,e); addPlayerEntity(o, e); addPlayerInventory(o, e); }
                case CHAT -> o.addProperty("message", extractMessage(e));
                case COMPAT -> { addBlock(o, e); addEntity(o, e, true); addItem(o, e); addPlayerInventory(o, e); addContainer(o, e); }
                default -> throw new IllegalArgumentException("Unexpected table kind: " + kind);
            }
            body.append(GzipJson.GSON.toJson(o)).append('\n');
        }
        execute(body.toString(), timeoutSec(), false, true, true);
    }

    private JsonObject baseJson(LogEntry e) {
        JsonObject o = new JsonObject();
        o.addProperty("id", e.id);
        o.addProperty("ts_ms", Math.max(0L, e.ts));
        o.addProperty("dim", safeString(e.dim));
        o.addProperty("x", e.x);
        o.addProperty("y", e.y);
        o.addProperty("z", e.z);
        o.addProperty("chunk_x", floorDiv(e.x, 16));
        o.addProperty("chunk_z", floorDiv(e.z, 16));
        o.addProperty("region_x", floorDiv(e.x, 512));
        o.addProperty("region_z", floorDiv(e.z, 512));
        o.addProperty("action", e.type == null ? 0 : e.type.ordinal());
        o.addProperty("actor_name", safeString(e.actorName));
        o.addProperty("actor_name_lc", safeString(e.actorName).toLowerCase(Locale.ROOT));
        o.addProperty("actor_uuid", e.actorUuid == null ? "" : e.actorUuid.toString());
        o.addProperty("source", safeString(e.source));
        o.addProperty("extra", EntityLogIdentity.storageExtra(e,safeString(e.extra)));
        return o;
    }

    private static void addBlock(JsonObject o, LogEntry e) {
        o.addProperty("block_before", safeString(e.blockBefore));
        o.addProperty("be_before", safeString(e.beBefore));
        o.addProperty("block_after", safeString(e.blockAfter));
        o.addProperty("be_after", safeString(e.beAfter));
    }

    private static void addEntity(JsonObject o, LogEntry e, boolean includeNbt) {
        o.addProperty("entity_type", safeString(e.entityType));
        o.addProperty("entity_uuid", e.entityUuid == null ? "" : e.entityUuid.toString());
        if (includeNbt) o.addProperty("entity_nbt", safeString(e.entityNbt));
    }

    private static void addPlayerEntity(JsonObject o, LogEntry e) {
        // avilixlogger_players intentionally has no entity_type column.
        // Do not emit entity_type here: otherwise reads and strict inserts can break on split schema.
        o.addProperty("entity_uuid", e.entityUuid == null ? "" : e.entityUuid.toString());
        o.addProperty("entity_nbt", safeString(e.entityNbt));
    }

    private static void addItem(JsonObject o, LogEntry e) {
        o.addProperty("item_stack", safeString(e.itemStackNbt));
        o.addProperty("count", e.count);
    }

    private static void addPlayerInventory(JsonObject o, LogEntry e) {
        o.addProperty("player_inv_before", safeString(e.playerInvBefore));
        o.addProperty("player_inv_after", safeString(e.playerInvAfter));
    }

    private static void addContainer(JsonObject o, LogEntry e) {
        o.addProperty("container_slots_before", safeString(e.containerSlotsBefore));
        o.addProperty("container_slots_after", safeString(e.containerSlotsAfter));
    }

    private static String extractMessage(LogEntry e) {
        return safeString(e.extra);
    }

    @Override
    public List<LogEntry> query(LogQuery q) {
        return select(q, false);
    }

    @Override
    public List<LogEntry> queryReverse(LogQuery q) {
        return select(q, true);
    }

    private static String queryOrder(LogQuery q, boolean reverse) {
        String direction = reverse ? "DESC" : "ASC";
        return q.chronological ? " ORDER BY ts_ms " + direction + ", id " + direction : " ORDER BY id " + direction;
    }
    private static java.util.Comparator<LogEntry> queryComparator(LogQuery q, boolean reverse) {
        java.util.Comparator<LogEntry> order = q.chronological
                ? java.util.Comparator.comparingLong((LogEntry row)->row.ts).thenComparingLong(row->row.id)
                : java.util.Comparator.comparingLong(row->row.id);
        return reverse ? order.reversed() : order;
    }
    private static void appendRecordCursor(StringBuilder sql, LogQuery q, boolean reverse) {
        if (q.exactId > 0) sql.append(" AND id = ").append(q.exactId);
        if (q.exactIds != null && q.exactIds.length > 0) {
            if (q.exactIds.length > 2000) throw new IllegalArgumentException("Too many selected record IDs");
            sql.append(" AND id IN (");
            for (int i=0;i<q.exactIds.length;i++) {
                if(q.exactIds[i]<=0)throw new IllegalArgumentException("Invalid selected record ID");
                if(i>0)sql.append(',');sql.append(q.exactIds[i]);
            }
            sql.append(')');
        }
        long id = reverse ? q.beforeId : q.afterId;
        if (id <= 0) return;
        String compare = reverse ? " < " : " > ";
        if(q.chronological) sql.append(" AND (ts_ms").append(compare).append(q.cursorTs)
                .append(" OR (ts_ms = ").append(q.cursorTs).append(" AND id").append(compare).append(id).append("))");
        else sql.append(" AND id").append(compare).append(id);
    }
    private List<LogEntry> select(LogQuery q, boolean reverse) {
        if (q == null) return List.of();
        if (!splitSchema) return selectLegacy(q, reverse);
        if (useFeedTable && !q.requireDetails) {
            List<LogEntry> feedRows = selectFeed(q, reverse);
            if (feedRows != null && !feedRows.isEmpty()) {
                ArrayList<LogEntry> merged = new ArrayList<>(feedRows);
                if (shouldReadLegacyUnifiedTable()) {
                    merged.addAll(selectLegacy(q, reverse));
                    merged = dedupeById(merged);
                }
                merged.sort(queryComparator(q, reverse));
                int limit = Math.max(1, q.limit);
                if (merged.size() > limit) return new ArrayList<>(merged.subList(0, limit));
                return merged;
            }
            // Empty can be a real result, but on upgraded servers it can also mean the feed table is
            // missing/old/broken. Fall through to detail tables as a correctness fallback.
        }

        List<TableKind> kinds = tablesForQuery(q);
        ArrayList<LogEntry> out = new ArrayList<>();
        try {
            if (!kinds.isEmpty()) {
                String sql = buildSplitSelectSql(q, reverse, kinds);
                out.addAll(parseSplitJsonEachRow(execute(sql, queryTimeoutSec(q))));
            }
            if (shouldReadLegacyUnifiedTable()) {
                out.addAll(selectLegacy(q, reverse));
            }
            if (!q.requireDetails && reverse && useFeedTable && (out.isEmpty() || Math.max(1, q.limit) <= 128)) {
                // Details may be disabled for non-rollback events; still return lightweight rows for GUI/details.
                // Do not use this path for large rollback scans.
                out.addAll(selectFeed(q, true));
                out = dedupeById(out);
            }
            out.sort(queryComparator(q, reverse));
            int limit = Math.max(1, q.limit);
            if (out.size() > limit) return new ArrayList<>(out.subList(0, limit));
            markHealthy();
            return out;
        } catch (Throwable e) {
            if (disableActorNameLcOnSchemaError(e) || disableSpatialHelperColumnsOnSchemaError(e)) {
                return select(q, reverse);
            }
            markUnhealthy(e);
            AvilixLoggerMod.LOGGER.error("[AvilixLogger] ClickHouse split query failed", e);
            return selectSplitTablesIndividually(q, reverse, kinds);
        }
    }

    private List<LogEntry> selectSplitTablesIndividually(LogQuery q, boolean reverse, List<TableKind> kinds) {
        if (q == null || kinds == null || kinds.isEmpty()) return List.of();
        ArrayList<LogEntry> out = new ArrayList<>();
        for (TableKind kind : kinds) {
            try {
                StringBuilder sql = new StringBuilder(2048);
                sql.append(selectFromSplitTable(kind, q, reverse))
                        .append(queryOrder(q, reverse))
                        .append(" LIMIT ").append(Math.max(1, q.limit))
                        .append(" FORMAT JSONEachRow");
                out.addAll(parseSplitJsonEachRow(execute(sql.toString(), queryTimeoutSec(q))));
            } catch (Throwable tableError) {
                if (disableActorNameLcOnSchemaError(tableError) || disableSpatialHelperColumnsOnSchemaError(tableError)) {
                    try {
                        StringBuilder retrySql = new StringBuilder(2048);
                        retrySql.append(selectFromSplitTable(kind, q, reverse))
                                .append(queryOrder(q, reverse))
                                .append(" LIMIT ").append(Math.max(1, q.limit))
                                .append(" FORMAT JSONEachRow");
                        out.addAll(parseSplitJsonEachRow(execute(retrySql.toString(), queryTimeoutSec(q))));
                        continue;
                    } catch (Throwable retryError) {
                        tableError = retryError;
                    }
                }
                try {
                    StringBuilder minimalSql = new StringBuilder(2048);
                    minimalSql.append(selectFromSplitTableMinimal(kind, q, reverse))
                            .append(queryOrder(q, reverse))
                            .append(" LIMIT ").append(Math.max(1, q.limit))
                            .append(" FORMAT JSONEachRow");
                    out.addAll(parseSplitJsonEachRow(execute(minimalSql.toString(), queryTimeoutSec(q))));
                    AvilixLoggerMod.LOGGER.warn("[AvilixLogger] ClickHouse split table query used minimal fallback. table={}, error={}", kind.suffix, tableError.toString());
                } catch (Throwable minimalError) {
                    throw new IllegalStateException("ClickHouse could not read table " + kind.suffix
                            + "; refusing to return a partial page", minimalError);
                }
            }
        }
        if (shouldReadLegacyUnifiedTable()) {
            out.addAll(selectLegacy(q, reverse));
            out = dedupeById(out);
        }
        out.sort(queryComparator(q, reverse));
        int limit = Math.max(1, q.limit);
        if (out.size() > limit) return new ArrayList<>(out.subList(0, limit));
        if (!out.isEmpty()) markHealthy();
        return out;
    }


    private List<LogEntry> selectFeed(LogQuery q, boolean reverse) {
        StringBuilder sql = new StringBuilder(2048);
        sql.append("SELECT id, ts_ms, dim, x, y, z, action, actor_name, actor_uuid, target_kind, target_id, item_count, source, short_text, extra, has_details ")
                .append("FROM ").append(qualifiedFeedTable());
        appendFeedWhere(sql, q, reverse);
        sql.append(queryOrder(q, reverse))
                .append(" LIMIT ").append(Math.max(1, q.limit))
                .append(" FORMAT JSONEachRow");
        try {
            List<LogEntry> rows = parseFeedJsonEachRow(execute(sql.toString(), queryTimeoutSec(q)));
            markHealthy();
            return rows;
        } catch (Throwable e) {
            if (disableActorNameLcOnSchemaError(e) || disableSpatialHelperColumnsOnSchemaError(e)) {
                return selectFeed(q, reverse);
            }
            List<LogEntry> fallback = selectFeedMinimal(q, reverse, e);
            if (fallback != null) return fallback;
            markUnhealthy(e);
            AvilixLoggerMod.LOGGER.error("[AvilixLogger] ClickHouse feed query failed", e);
            throw new IllegalStateException("ClickHouse feed query failed; refusing to return a partial page", e);
        }
    }

    private List<LogEntry> selectFeedMinimal(LogQuery q, boolean reverse, Throwable original) {
        if (requiresSearchColumns(q)) return null;
        try {
            StringBuilder sql = new StringBuilder(1536);
            sql.append("SELECT id, ts_ms, dim, x, y, z, action, actor_name, actor_uuid, ")
                    .append("'' AS target_kind, '' AS target_id, 0 AS item_count, '' AS source, '' AS short_text, '' AS extra, 0 AS has_details ")
                    .append("FROM ").append(qualifiedFeedTable());
            appendFeedWhere(sql, q, reverse, false);
            sql.append(queryOrder(q, reverse))
                    .append(" LIMIT ").append(Math.max(1, q.limit))
                    .append(" FORMAT JSONEachRow");
            List<LogEntry> rows = parseFeedJsonEachRow(execute(sql.toString(), queryTimeoutSec(q)));
            AvilixLoggerMod.LOGGER.warn("[AvilixLogger] ClickHouse feed query used minimal fallback after schema/read error: {}", original == null ? "unknown" : original.toString());
            markHealthy();
            return rows;
        } catch (Throwable fallbackError) {
            if (disableActorNameLcOnSchemaError(fallbackError) || disableSpatialHelperColumnsOnSchemaError(fallbackError)) {
                return selectFeedMinimal(q, reverse, original);
            }
            AvilixLoggerMod.LOGGER.warn("[AvilixLogger] ClickHouse feed minimal fallback failed: {}", fallbackError.toString());
            return null;
        }
    }

    private boolean disableActorNameLcOnSchemaError(Throwable t) {
        if (!useActorNameLcFilter || t == null) return false;
        String msg = String.valueOf(t.getMessage()).toLowerCase(Locale.ROOT);
        if (msg.contains("actor_name_lc")) {
            useActorNameLcFilter = false;
            AvilixLoggerMod.LOGGER.warn("[AvilixLogger] ClickHouse actor_name_lc is unavailable; falling back to lowerUTF8(actor_name) filters.");
            return true;
        }
        return false;
    }


    private boolean disableSpatialHelperColumnsOnSchemaError(Throwable t) {
        if (!useSpatialHelperColumns || t == null) return false;
        String msg = String.valueOf(t.getMessage()).toLowerCase(Locale.ROOT);
        if (msg.contains("region_x") || msg.contains("region_z") || msg.contains("chunk_x") || msg.contains("chunk_z")) {
            useSpatialHelperColumns = false;
            AvilixLoggerMod.LOGGER.warn("[AvilixLogger] ClickHouse spatial helper columns are unavailable; falling back to x/y/z-only position filters.");
            return true;
        }
        return false;
    }

    private String buildSplitSelectSql(LogQuery q, boolean reverse, List<TableKind> kinds) {
        StringBuilder sql = new StringBuilder(4096);
        sql.append("SELECT * FROM (");
        for (int i = 0; i < kinds.size(); i++) {
            if (i > 0) sql.append(" UNION ALL ");
            sql.append("(")
                    .append(selectFromSplitTable(kinds.get(i), q, reverse))
                    .append(queryOrder(q, reverse))
                    .append(" LIMIT ").append(Math.max(1, q.limit))
                    .append(")");
        }
        sql.append(")").append(queryOrder(q, reverse))
                .append(" LIMIT ").append(Math.max(1, q.limit))
                .append(" FORMAT JSONEachRow");
        return sql.toString();
    }

    private String selectFromSplitTable(TableKind kind, LogQuery q, boolean reverse) {
        StringBuilder sql = new StringBuilder(1024);
        sql.append("SELECT ")
                .append("id, ts_ms, dim, x, y, z, action, actor_name, actor_uuid, source, ")
                .append(extraSelectExpr(kind)).append(" AS extra, ")
                .append(selectExpr(kind, "block_before")).append(" AS block_before, ")
                .append(selectExpr(kind, "be_before")).append(" AS be_before, ")
                .append(selectExpr(kind, "block_after")).append(" AS block_after, ")
                .append(selectExpr(kind, "be_after")).append(" AS be_after, ")
                .append(selectExpr(kind, "entity_type")).append(" AS entity_type, ")
                .append(selectExpr(kind, "entity_uuid")).append(" AS entity_uuid, ")
                .append(selectExpr(kind, "entity_nbt")).append(" AS entity_nbt, ")
                .append(selectExpr(kind, "item_stack")).append(" AS item_stack, ")
                .append(selectExpr(kind, "count")).append(" AS count, ")
                .append(selectExpr(kind, "player_inv_before")).append(" AS player_inv_before, ")
                .append(selectExpr(kind, "player_inv_after")).append(" AS player_inv_after, ")
                .append(selectExpr(kind, "container_slots_before")).append(" AS container_slots_before, ")
                .append(selectExpr(kind, "container_slots_after")).append(" AS container_slots_after ")
                .append("FROM ").append(qualifiedSplitTable(kind));
        appendWhere(sql, q, reverse, kind);
        return sql.toString();
    }

    private String selectFromSplitTableMinimal(TableKind kind, LogQuery q, boolean reverse) {
        if (requiresSearchColumns(q)) throw new IllegalStateException("Схема БД не поддерживает выбранные фильтры; неполная страница запрещена");
        StringBuilder sql = new StringBuilder(768);
        sql.append("SELECT ")
                .append("id, ts_ms, dim, x, y, z, action, actor_name, actor_uuid, '' AS source, ")
                .append("'' AS extra, ")
                .append("'' AS block_before, '' AS be_before, '' AS block_after, '' AS be_after, ")
                .append("'' AS entity_type, '' AS entity_uuid, '' AS entity_nbt, ")
                .append("'' AS item_stack, 0 AS count, ")
                .append("'' AS player_inv_before, '' AS player_inv_after, ")
                .append("'' AS container_slots_before, '' AS container_slots_after ")
                .append("FROM ").append(qualifiedSplitTable(kind));
        appendWhere(sql, q, reverse, kind, false);
        return sql.toString();
    }

    private String extraSelectExpr(TableKind kind) {
        if (kind == TableKind.CHAT) {
            // Some upgraded tables have historical chat text in `message` while `extra` was added later.
            return "if(empty(extra), message, extra)";
        }
        return "extra";
    }

    private String selectExpr(TableKind kind, String column) {
        boolean has = switch (column) {
            case "be_after" -> kind != TableKind.CHAT;
            case "block_before", "be_before", "block_after" -> kind != TableKind.CHAT;
            case "entity_type" -> kind == TableKind.CONTAINERS || kind == TableKind.ENTITIES || kind == TableKind.COMPAT;
            case "entity_uuid" -> kind == TableKind.CONTAINERS || kind == TableKind.ENTITIES || kind == TableKind.PLAYERS || kind == TableKind.COMPAT;
            case "entity_nbt" -> kind == TableKind.ENTITIES || kind == TableKind.PLAYERS || kind == TableKind.COMPAT;
            case "item_stack", "count" -> kind == TableKind.CONTAINERS || kind == TableKind.ENTITIES || kind == TableKind.ITEMS || kind == TableKind.COMPAT;
            case "player_inv_before", "player_inv_after" -> kind == TableKind.BLOCKS || kind == TableKind.ITEMS || kind == TableKind.PLAYERS || kind == TableKind.COMPAT;
            case "container_slots_before", "container_slots_after" -> kind == TableKind.BLOCKS || kind == TableKind.CONTAINERS || kind == TableKind.COMPAT;
            default -> false;
        };
        if (!has) return "count".equals(column) ? "0" : "''";
        return column;
    }


    private void appendFeedWhere(StringBuilder sql, LogQuery q, boolean reverse) {
        appendFeedWhere(sql, q, reverse, true);
    }

    private void appendFeedWhere(StringBuilder sql, LogQuery q, boolean reverse, boolean includeOptionalFilters) {
        sql.append(" WHERE ts_ms >= ").append(Math.max(0L, q.sinceTs))
                .append(" AND ts_ms <= ").append(Math.max(0L, q.untilTs));

        boolean allDims = isAllDimensions(q.dim);
        if (!allDims) sql.append(" AND dim = ").append(sqlString(q.dim));

        if (q.types != null && !q.types.isEmpty()) {
            sql.append(" AND action IN (");
            int i = 0;
            for (ActionType t : q.types) {
                if (i++ > 0) sql.append(',');
                sql.append(t.ordinal());
            }
            sql.append(')');
        } else if (q.type != null) {
            sql.append(" AND action = ").append(q.type.ordinal());
        }

        if (!q.actorNames.isEmpty()) {
            appendActorsWhere(sql, q.actorNames, useActorNameLcFilter);
        } else if (q.actorName != null && !q.actorName.isBlank()) {
            appendActorWhere(sql, q.actorName);
        }

        if (q.sourcePrefix != null) sql.append(" AND startsWith(source, ").append(sqlString(q.sourcePrefix)).append(')');
        if (q.backpackId != null) sql.append(" AND startsWith(source, ").append(sqlString(BackpackIds.prefix(q.backpackId))).append(')');
        if (q.cartId != null) sql.append(" AND startsWith(source, ").append(sqlString(CartAuditContext.prefix(q.cartId))).append(')');
        appendConstructionWhere(sql,q,"source");
        appendPositionWhere(sql, q);
        appendFeedOptionalFilters(sql, q);
        q.guiVisibility.appendWhere(sql, ClickHouseLogStorage::sqlString, "extra");

        appendRecordCursor(sql,q,reverse);
    }

    private void appendWhere(StringBuilder sql, LogQuery q, boolean reverse, TableKind kind) {
        appendWhere(sql, q, reverse, kind, true);
    }

    private void appendWhere(StringBuilder sql, LogQuery q, boolean reverse, TableKind kind, boolean includeOptionalFilters) {
        sql.append(" WHERE ts_ms >= ").append(Math.max(0L, q.sinceTs))
                .append(" AND ts_ms <= ").append(Math.max(0L, q.untilTs));

        boolean allDims = isAllDimensions(q.dim);
        if (!allDims) sql.append(" AND dim = ").append(sqlString(q.dim));

        if (q.types != null && !q.types.isEmpty()) {
            sql.append(" AND action IN (");
            int i = 0;
            for (ActionType t : q.types) {
                if (i++ > 0) sql.append(',');
                sql.append(t.ordinal());
            }
            sql.append(')');
        } else if (q.type != null) {
            sql.append(" AND action = ").append(q.type.ordinal());
        }

        if (!q.actorNames.isEmpty()) {
            appendActorsWhere(sql, q.actorNames, useActorNameLcFilter);
        } else if (q.actorName != null && !q.actorName.isBlank()) {
            appendActorWhere(sql, q.actorName);
        }

        if (q.sourcePrefix != null) sql.append(" AND startsWith(source, ").append(sqlString(q.sourcePrefix)).append(')');
        if (q.backpackId != null) sql.append(" AND startsWith(source, ").append(sqlString(BackpackIds.prefix(q.backpackId))).append(')');
        if (q.cartId != null) sql.append(" AND startsWith(source, ").append(sqlString(CartAuditContext.prefix(q.cartId))).append(')');
        appendConstructionWhere(sql,q,"source");
        appendPositionWhere(sql, q);
        appendSplitOptionalFilters(sql, q, kind);
        q.guiVisibility.appendWhere(sql, ClickHouseLogStorage::sqlString, extraSelectExpr(kind));

        appendRecordCursor(sql,q,reverse);
    }


    private void appendFeedOptionalFilters(StringBuilder sql, LogQuery q) {
        if (q == null) return;
        String block = normalizeSqlNeedle(q.blockIdFilter);
        if (!block.isBlank()) {
            appendSearchAlternatives(sql,block,q.blockAliases,"target_id","short_text","extra","source");
        }
        String planeName = normalizeSqlNeedle(q.planeNameFilter);
        if (!planeName.isBlank()) {
            appendInsensitiveContainsAny(sql, planeName, "target_id", "short_text", "extra");
        }
        String text = normalizeSqlNeedle(q.extraTextFilter);
        if (!text.isBlank()) {
            appendInsensitiveContainsAny(sql, text, "target_id", "short_text", "extra", "source");
        }
        appendSearchFilters(sql,q,"target_id","extra","short_text","source","target_id");
    }

    private void appendSplitOptionalFilters(StringBuilder sql, LogQuery q, TableKind kind) {
        if (q == null || kind == null) return;
        String block = normalizeSqlNeedle(q.blockIdFilter);
        if (!block.isBlank()) {
            switch (kind) {
                case BLOCKS, CONTAINERS, COMPAT -> appendSearchAlternatives(sql,block,q.blockAliases,"block_before","block_after","extra","source");
                default -> appendSearchAlternatives(sql,block,q.blockAliases,"extra","source");
            }
        }

        String planeName = normalizeSqlNeedle(q.planeNameFilter);
        if (!planeName.isBlank()) {
            switch (kind) {
                case ENTITIES, COMPAT -> appendInsensitiveContainsAny(sql, planeName, "entity_type", "entity_nbt", "item_stack", "extra", "source");
                default -> appendInsensitiveContainsAny(sql, planeName, "extra", "source");
            }
        }

        String text = normalizeSqlNeedle(q.extraTextFilter);
        if (!text.isBlank()) {
            appendInsensitiveContainsAny(sql, text, "extra", "source");
        }
        appendSearchFilters(sql,q,selectExpr(kind,"entity_type"),extraSelectExpr(kind),selectExpr(kind,"entity_nbt"),"source",
                selectExpr(kind,"block_before"),selectExpr(kind,"block_after"),selectExpr(kind,"item_stack"));
    }

    private static boolean requiresSearchColumns(LogQuery q) {
        return q.guiVisibility.active()||q.constructionId!=null||q.sourcePrefix!=null||q.cartId!=null||q.backpackId!=null||q.planeOnly
                ||java.util.stream.Stream.of(q.blockIdFilter,q.planeNameFilter,q.extraTextFilter,q.owner,q.textFilter,q.trainNameFilter,q.backpackNeedle).anyMatch(x->x!=null&&!x.isBlank());
    }
    private static void appendSearchFilters(StringBuilder sql,LogQuery q,String entity,String extra,String nbt,String source,String... targets) {
        var ownerColumns=new ArrayList<String>(List.of(extra,nbt));ownerColumns.addAll(List.of(targets));
        appendInsensitiveContainsAny(sql,q.owner,ownerColumns.toArray(String[]::new));
        appendInsensitiveContainsAny(sql,q.trainNameFilter,extra);
        appendInsensitiveContainsAny(sql,q.backpackNeedle,extra);
        if(q.planeOnly){
            sql.append(" AND (action IN (");int n=0;
            for(ActionType type:ActionType.values())if(LogSearchPredicate.dedicatedPlane(type)){if(n++>0)sql.append(',');sql.append(type.ordinal());}
            sql.append(") OR positionCaseInsensitiveUTF8(").append(entity).append(", 'aircraft') > 0 OR positionCaseInsensitiveUTF8(").append(entity).append(", 'plane') > 0 OR positionCaseInsensitiveUTF8(").append(extra).append(", 'aircraft') > 0 OR positionCaseInsensitiveUTF8(").append(extra).append(", 'plane') > 0)");
        }
        if(q.textFilter!=null&&!q.textFilter.isBlank()){
            String needle=q.textFilter.trim().toLowerCase(Locale.ROOT);var columns=new java.util.ArrayList<String>(List.of("actor_name",source,extra,entity,nbt));columns.addAll(List.of(targets));
            sql.append(" AND (");int n=0;
            for(String column:columns){if(n++>0)sql.append(" OR ");sql.append("positionCaseInsensitiveUTF8(").append(column).append(", ").append(sqlString(needle)).append(") > 0");}
            appendAliases(sql,q.textAliases,columns.toArray(String[]::new));
            for(ActionType type:ActionType.values())if(LogText.actionLabel(type).toLowerCase(Locale.ROOT).contains(needle))sql.append(" OR action = ").append(type.ordinal());
            sql.append(')');
        }
    }

    private static void appendAliases(StringBuilder sql,List<String> aliases,String... columns){
        if(aliases==null||aliases.isEmpty())return;
        String values=aliases.stream().map(ClickHouseLogStorage::sqlString).collect(java.util.stream.Collectors.joining(",","[","]"));
        for(String column:columns)sql.append(" OR multiSearchAnyCaseInsensitiveUTF8(").append(column).append(", ").append(values).append(") > 0");
    }
    private static void appendSearchAlternatives(StringBuilder sql,String needle,List<String> aliases,String... columns){
        if(needle==null||needle.isBlank())return;
        sql.append(" AND (");int n=0;for(String column:columns){if(n++>0)sql.append(" OR ");sql.append("positionCaseInsensitiveUTF8(").append(column).append(", ").append(sqlString(needle)).append(") > 0");}
        appendAliases(sql,aliases,columns);sql.append(')');
    }

    private static void appendInsensitiveContainsAny(StringBuilder sql, String needle, String... columns) {
        if (sql == null || needle == null || needle.isBlank() || columns == null || columns.length == 0) return;
        sql.append(" AND (");
        int n = 0;
        String lit = sqlString(needle.toLowerCase(Locale.ROOT));
        for (String column : columns) {
            if (column == null || column.isBlank()) continue;
            if (n++ > 0) sql.append(" OR ");
            sql.append("positionCaseInsensitiveUTF8(").append(column).append(", ").append(lit).append(") > 0");
        }
        if (n == 0) sql.append("1");
        sql.append(')');
    }

    private static String normalizeSqlNeedle(String s) {
        if (s == null) return "";
        String out = s.trim().toLowerCase(Locale.ROOT);
        while (!out.isEmpty()) {
            char c0 = out.charAt(0);
            if (c0 == '\'' || c0 == '"' || c0 == '`' || Character.isWhitespace(c0)) out = out.substring(1).trim();
            else break;
        }
        while (!out.isEmpty()) {
            char c1 = out.charAt(out.length() - 1);
            if (c1 == '\'' || c1 == '"' || c1 == '`' || Character.isWhitespace(c1)) out = out.substring(0, out.length() - 1).trim();
            else break;
        }
        return out;
    }

    private static void appendActorsWhere(StringBuilder sql, List<String> names, boolean indexed) {
        sql.append(indexed ? " AND actor_name_lc IN (" : " AND lowerUTF8(actor_name) IN (");
        for (int i = 0; i < names.size(); i++) {
            if (i != 0) sql.append(',');
            sql.append(sqlString(names.get(i).toLowerCase(Locale.ROOT)));
        }
        sql.append(')');
    }

    private void appendActorWhere(StringBuilder sql, String actorName) {
        String normalized = safeString(actorName).toLowerCase(Locale.ROOT);
        if (useActorNameLcFilter) {
            sql.append(" AND actor_name_lc = ").append(sqlString(normalized));
        } else {
            sql.append(" AND lowerUTF8(actor_name) = ").append(sqlString(normalized));
        }
    }


    private void appendPositionWhere(StringBuilder sql, LogQuery q) {
        if (q.exactPos != null) {
            int x = q.exactPos.getX();
            int y = q.exactPos.getY();
            int z = q.exactPos.getZ();
            if (useSpatialHelperColumns) {
                sql.append(" AND region_x = ").append(floorDiv(x, 512))
                        .append(" AND region_z = ").append(floorDiv(z, 512))
                        .append(" AND chunk_x = ").append(floorDiv(x, 16))
                        .append(" AND chunk_z = ").append(floorDiv(z, 16));
            }
            sql.append(" AND x = ").append(x)
                    .append(" AND y = ").append(y)
                    .append(" AND z = ").append(z);
        } else if (q.minPos != null && q.maxPos != null) {
            BlockPos min = q.minPos;
            BlockPos max = q.maxPos;
            int minX = Math.min(min.getX(), max.getX());
            int maxX = Math.max(min.getX(), max.getX());
            int minY = Math.min(min.getY(), max.getY());
            int maxY = Math.max(min.getY(), max.getY());
            int minZ = Math.min(min.getZ(), max.getZ());
            int maxZ = Math.max(min.getZ(), max.getZ());
            if (useSpatialHelperColumns) {
                sql.append(" AND region_x BETWEEN ").append(floorDiv(minX, 512)).append(" AND ").append(floorDiv(maxX, 512))
                        .append(" AND region_z BETWEEN ").append(floorDiv(minZ, 512)).append(" AND ").append(floorDiv(maxZ, 512))
                        .append(" AND chunk_x BETWEEN ").append(floorDiv(minX, 16)).append(" AND ").append(floorDiv(maxX, 16))
                        .append(" AND chunk_z BETWEEN ").append(floorDiv(minZ, 16)).append(" AND ").append(floorDiv(maxZ, 16));
            }
            ChunkLogSearch.appendBounds(sql,q,min,max);
        }
    }

    private List<LogEntry> selectLegacy(LogQuery q, boolean reverse) {
        if (!requiresSearchColumns(q)) return selectLegacyBatch(q,reverse);
        var out=new ArrayList<LogEntry>();var scan=q.copy();scan.limit=Math.min(1000,Math.max(128,q.limit*2));
        int scanned=0;long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while(out.size()<Math.max(1,q.limit)){
            if(Thread.currentThread().isInterrupted()||System.nanoTime()>deadline||scanned>=32000)throw new IllegalStateException("Поиск в старом сжатом журнале превысил лимит; сузьте дату/радиус");
            var raw=selectLegacyBatch(scan,reverse);scanned+=raw.size();
            for(var row:raw)if(LogSearchPredicate.matches(row,q)){out.add(row);if(out.size()>=Math.max(1,q.limit))break;}
            if(raw.size()<scan.limit)break;
            long cursor=raw.getLast().id;if(cursor<=0||cursor==(reverse?scan.beforeId:scan.afterId))throw new IllegalStateException("Неверный курсор старого журнала");
            if(reverse)scan.beforeId=cursor;else scan.afterId=cursor;
            scan.cursorTs=raw.getLast().ts;
        }
        return out;
    }
    private List<LogEntry> selectLegacyBatch(LogQuery q, boolean reverse) {
        if (splitSchema && !shouldReadLegacyUnifiedTable()) return List.of();
        StringBuilder sql = new StringBuilder();
        boolean allDims = isAllDimensions(q.dim);
        sql.append("SELECT id, ts_ms, data FROM ").append(qualifiedLegacyTable())
                .append(" WHERE ts_ms >= ").append(Math.max(0L, q.sinceTs))
                .append(" AND ts_ms <= ").append(Math.max(0L, q.untilTs));

        if (!allDims) sql.append(" AND dim = ").append(sqlString(q.dim));

        if (q.types != null && !q.types.isEmpty()) {
            sql.append(" AND action IN (");
            int i = 0;
            for (ActionType t : q.types) {
                if (i++ > 0) sql.append(',');
                sql.append(t.ordinal());
            }
            sql.append(')');
        } else if (q.type != null) {
            sql.append(" AND action = ").append(q.type.ordinal());
        }

        if (!q.actorNames.isEmpty()) {
            appendActorsWhere(sql, q.actorNames, false);
        } else if (q.actorName != null && !q.actorName.isBlank()) {
            sql.append(" AND lowerUTF8(actor_name) = ").append(sqlString(q.actorName.toLowerCase(Locale.ROOT)));
        }

        if (q.exactPos != null) {
            sql.append(" AND x = ").append(q.exactPos.getX())
                    .append(" AND y = ").append(q.exactPos.getY())
                    .append(" AND z = ").append(q.exactPos.getZ());
        } else if (q.minPos != null && q.maxPos != null) {
            BlockPos min = q.minPos;
            BlockPos max = q.maxPos;
            ChunkLogSearch.appendBounds(sql,q,min,max);
        }

        appendRecordCursor(sql,q,reverse);
        sql.append(queryOrder(q,reverse));
        sql.append(" LIMIT ").append(Math.max(1, q.limit));
        sql.append(" FORMAT TabSeparated");

        List<LogEntry> out = new ArrayList<>();
        try {
            String response = execute(sql.toString(), queryTimeoutSec(q));
            if (response == null || response.isBlank()) {
                markHealthy();
                return out;
            }
            int lineNumber = 0;
            for (var lines = response.lines().iterator(); lines.hasNext(); lineNumber++) {
                String line = lines.next();
                if (line == null || line.isBlank()) continue;
                int tab = line.indexOf('\t');
                int timestampEnd = tab < 0 ? -1 : line.indexOf('\t', tab + 1);
                if (tab <= 0 || timestampEnd < 0)
                    throw new IllegalStateException("Invalid unified ClickHouse row at response line " + (lineNumber + 1));
                long id, timestamp;
                try {
                    id = Long.parseLong(line, 0, tab, 10);
                    timestamp = Long.parseLong(line, tab + 1, timestampEnd, 10);
                } catch (NumberFormatException invalidKey) {
                    throw new IllegalStateException("Invalid unified ClickHouse key at response line " + (lineNumber + 1), invalidKey);
                }
                String data = line.substring(timestampEnd + 1).trim();
                if (data.isBlank()) throw new IllegalStateException("Missing unified ClickHouse payload at response line " + (lineNumber + 1));
                byte[] gz = Base64.getDecoder().decode(data);
                LogEntry e = GzipJson.fromGzippedJsonBytes(gz, LogEntry.class);
                if (e == null) throw new IllegalStateException("Empty unified ClickHouse payload at response line " + (lineNumber + 1));
                e.id = id;
                e.ts = timestamp;
                out.add(e);
            }
            markHealthy();
        } catch (Throwable e) {
            if (splitSchema && readLegacyUnifiedTable && isUnknownLegacyTableError(e)) {
                disableLegacyCompatibilityRead(e);
                markHealthy();
                return List.of();
            }
            throw new IllegalStateException("ClickHouse unified-table query failed; refusing to return an empty/partial page", e);
        }
        return out;
    }

    private void initializeLegacyCompatibilityRead() {
        if (!splitSchema || !readLegacyUnifiedTable) return;
        try {
            String exists = execute("EXISTS TABLE " + qualifiedLegacyTable(), timeoutSec());
            if (!"1".equals(safeString(exists).trim())) {
                disableLegacyCompatibilityRead(null);
            }
        } catch (Throwable probeError) {
            // A failed probe must not disable compatibility reads by itself: older ClickHouse builds
            // or restricted users may reject EXISTS even though the legacy table is readable.
            AvilixLoggerMod.LOGGER.warn(
                    "[AvilixLogger] Could not probe optional legacy ClickHouse table {}; compatibility read will be verified lazily: {}",
                    qualifiedLegacyTable(), rootMessage(probeError));
        }
    }

    private boolean shouldReadLegacyUnifiedTable() {
        return readLegacyUnifiedTable && legacyUnifiedTableReadable;
    }

    private void disableLegacyCompatibilityRead(Throwable cause) {
        if (!legacyUnifiedTableReadable) return;
        legacyUnifiedTableReadable = false;
        String reason = cause == null ? "table does not exist" : rootMessage(cause);
        AvilixLoggerMod.LOGGER.warn(
                "[AvilixLogger] Optional legacy ClickHouse table {} is unavailable; disabling compatibility reads for this runtime. Split/feed logging and GUI queries remain active. reason={}",
                qualifiedLegacyTable(), reason);
    }

    private static boolean isUnknownLegacyTableError(Throwable error) {
        String message = rootMessage(error).toLowerCase(Locale.ROOT);
        return message.contains("unknown_table")
                || message.contains("unknown table expression identifier")
                || message.contains("code: 60");
    }


    private static ArrayList<LogEntry> dedupeById(List<LogEntry> in) {
        LinkedHashMap<Long, LogEntry> byId = new LinkedHashMap<>();
        if (in != null) {
            for (LogEntry e : in) {
                if (e == null) continue;
                LogEntry prev = byId.get(e.id);
                if (prev == null || isLightweight(prev) && !isLightweight(e)) {
                    byId.put(e.id, e);
                }
            }
        }
        return new ArrayList<>(byId.values());
    }

    private static boolean isLightweight(LogEntry e) {
        if (e == null) return true;
        return isBlank(e.beBefore) && isBlank(e.beAfter)
                && isBlank(e.containerSlotsBefore) && isBlank(e.containerSlotsAfter)
                && isBlank(e.entityNbt) && isBlank(e.playerInvBefore) && isBlank(e.playerInvAfter);
    }

    private List<LogEntry> parseFeedJsonEachRow(String response) {
        if (response == null || response.isBlank()) return List.of();
        ArrayList<LogEntry> out = new ArrayList<>();
        int lineNumber = 0;
        for (var lines = response.lines().iterator(); lines.hasNext(); lineNumber++) {
            String line = lines.next();
            if (line == null || line.isBlank()) continue;
            try {
                JsonObject o = JsonParser.parseString(line).getAsJsonObject();
                LogEntry e = new LogEntry();
                e.id = getRequiredLong(o, "id");
                e.ts = getRequiredLong(o, "ts_ms");
                e.dim = nullIfBlank(getString(o, "dim"));
                int action = (int) getRequiredLong(o, "action");
                ActionType[] values = ACTION_TYPES;
                e.type = action >= 0 && action < values.length ? values[action] : null;
                e.actorName = nullIfBlank(getString(o, "actor_name"));
                e.actorUuid = parseUuid(getString(o, "actor_uuid"));
                e.source = nullIfBlank(getString(o, "source"));
                e.x = (int) getRequiredLong(o, "x");
                e.y = (int) getRequiredLong(o, "y");
                e.z = (int) getRequiredLong(o, "z");
                String targetKind = getString(o, "target_kind");
                String targetId = getString(o, "target_id");
                String shortText = getString(o, "short_text");
                e.count = (int) getLong(o, "item_count");
                hydrateFeedTarget(e, targetKind, targetId, shortText);
                e.extra = nullIfBlank(getString(o, "extra"));
                e.lightweight=true;e.fullSnapshot=e.extra!=null&&e.extra.contains("; full_snapshot=1")?Boolean.TRUE:null;
                EntityLogIdentity.restoreExtra(e);
                if (e.type == ActionType.CHAT_MESSAGE && e.extra == null) e.extra = shortText;
                out.add(e);
            } catch (Throwable parseError) {
                throw new IllegalStateException("Invalid ClickHouse feed row at response line " + (lineNumber + 1), parseError);
            }
        }
        return out;
    }

    private static void hydrateFeedTarget(LogEntry e, String targetKind, String targetId, String shortText) {
        String kind = safeString(targetKind);
        String id = safeString(targetId);
        if ("block".equals(kind)) {
            if (e.type == ActionType.BLOCK_BREAK) e.blockBefore = id;
            else e.blockAfter = id;
        } else if ("item".equals(kind)) {
            e.itemStackNbt = minimalItemSnbt(id, e.count);
        } else if ("entity".equals(kind)) {
            e.entityType = id;
        } else if ("train".equals(kind)) {
            e.extra = "{\"trainName\":\"" + id.replace("\"", "") + "\"}";
        } else if ("chat".equals(kind)) {
            e.extra = shortText;
        }
    }

    private List<LogEntry> parseSplitJsonEachRow(String response) {
        if (response == null || response.isBlank()) return List.of();
        ArrayList<LogEntry> out = new ArrayList<>();
        int lineNumber = 0;
        for (var lines = response.lines().iterator(); lines.hasNext(); lineNumber++) {
            String line = lines.next();
            if (line == null || line.isBlank()) continue;
            try {
                JsonObject o = JsonParser.parseString(line).getAsJsonObject();
                out.add(fromJson(o));
            } catch (Throwable parseError) {
                throw new IllegalStateException("Invalid ClickHouse detail row at response line " + (lineNumber + 1), parseError);
            }
        }
        return out;
    }

    private LogEntry fromJson(JsonObject o) {
        LogEntry e = new LogEntry();
        e.id = getRequiredLong(o, "id");
        e.ts = getRequiredLong(o, "ts_ms");
        e.dim = nullIfBlank(getString(o, "dim"));
        int action = (int) getRequiredLong(o, "action");
        ActionType[] values = ACTION_TYPES;
        e.type = action >= 0 && action < values.length ? values[action] : null;
        e.actorName = nullIfBlank(getString(o, "actor_name"));
        e.actorUuid = parseUuid(getString(o, "actor_uuid"));
        e.source = nullIfBlank(getString(o, "source"));
        e.x = (int) getRequiredLong(o, "x");
        e.y = (int) getRequiredLong(o, "y");
        e.z = (int) getRequiredLong(o, "z");
        e.blockBefore = nullIfBlank(getString(o, "block_before"));
        e.beBefore = nullIfBlank(getString(o, "be_before"));
        e.blockAfter = nullIfBlank(getString(o, "block_after"));
        e.beAfter = nullIfBlank(getString(o, "be_after"));
        e.entityType = nullIfBlank(getString(o, "entity_type"));
        e.entityUuid = parseUuid(getString(o, "entity_uuid"));
        e.entityNbt = nullIfBlank(getString(o, "entity_nbt"));
        e.itemStackNbt = nullIfBlank(getString(o, "item_stack"));
        e.count = (int) getLong(o, "count");
        e.playerInvBefore = nullIfBlank(getString(o, "player_inv_before"));
        e.playerInvAfter = nullIfBlank(getString(o, "player_inv_after"));
        e.containerSlotsBefore = nullIfBlank(getString(o, "container_slots_before"));
        e.containerSlotsAfter = nullIfBlank(getString(o, "container_slots_after"));
        e.extra = nullIfBlank(getString(o, "extra"));
        EntityLogIdentity.restoreExtra(e);
        return e;
    }

    @Override
    public void shutdown() {
        running = false;
        retentionWorker.interrupt();
        WeightedQueue.join(retentionWorker);
        AvilixLoggerMod.LOGGER.info("[AvilixLogger] ClickHouse storage stopped. written={}; undelivered batches remain in the journal", written);
    }

    private String execute(String sql, int timeoutSec) throws IOException {
        return execute(sql, timeoutSec, false, true, false);
    }

    private String execute(String sql, int timeoutSec, boolean async, boolean waitForAsync, boolean insert) throws IOException {
        String query = "user=" + urlEncode(user)
                + "&password=" + urlEncode(password)
                + "&max_execution_time=" + Math.max(1, timeoutSec)
                + "&input_format_skip_unknown_fields=1";
        if (insert) {
            // Already batched on a background sender. Synchronous acknowledgment works on older
            // MergeTree versions too, and avoids acknowledging data still in an async RAM buffer.
            String table = sql.substring(0, sql.indexOf(" FORMAT "));
            query += "&async_insert=0&insert_deduplicate=1&insert_deduplication_token="
                    + urlEncode(deliveryToken + ":" + table);
        }
        URL url = URI.create(endpoint + (endpoint.contains("?") ? "&" : "?") + query).toURL();
        byte[] body = sql.getBytes(StandardCharsets.UTF_8);

        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(5_000);
        conn.setReadTimeout(Math.max(1, timeoutSec) * 1000);
        conn.setRequestProperty("Content-Type", "text/plain; charset=UTF-8");
        conn.setRequestProperty("Accept", "text/plain");
        conn.setFixedLengthStreamingMode(body.length);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(body);
        }

        int code = conn.getResponseCode();
        byte[] bytes;
        if (code >= 200 && code < 300) {
            try (var in = conn.getInputStream()) { bytes = in.readAllBytes(); }
            return new String(bytes, StandardCharsets.UTF_8);
        }
        try (var err = conn.getErrorStream()) {
            bytes = err == null ? new byte[0] : err.readAllBytes();
        }
        throw new IOException("ClickHouse HTTP " + code + ": " + new String(bytes, StandardCharsets.UTF_8));
    }

    private List<TableKind> tablesForQuery(LogQuery q) {
        EnumSet<TableKind> kinds = EnumSet.noneOf(TableKind.class);
        if (q.types != null && !q.types.isEmpty()) {
            for (ActionType t : q.types) kinds.add(tableFor(t));
        } else if (q.type != null) {
            kinds.add(tableFor(q.type));
        } else {
            kinds.addAll(splitKinds());
        }
        kinds.remove(TableKind.LEGACY);
        return new ArrayList<>(kinds);
    }

    private static TableKind tableFor(LogEntry e) {
        return tableFor(e == null ? null : e.type);
    }

    private static TableKind tableFor(ActionType type) {
        if (type == null) return TableKind.COMPAT;
        return ACTION_TABLE.getOrDefault(type, TableKind.COMPAT);
    }

    private static EnumSet<TableKind> splitKinds() {
        return EnumSet.of(TableKind.BLOCKS, TableKind.CONTAINERS, TableKind.ENTITIES, TableKind.ITEMS, TableKind.PLAYERS, TableKind.CHAT, TableKind.COMPAT);
    }


    private void ensureSkippingIndexes() {
        ArrayList<String> tables = new ArrayList<>();
        if (useFeedTable) tables.add(qualifiedFeedTable());
        for (TableKind kind : splitKinds()) tables.add(qualifiedSplitTable(kind));

        for (String table : tables) {
            tryExecute("ALTER TABLE " + table + " ADD INDEX IF NOT EXISTS idx_ts_ms ts_ms TYPE minmax GRANULARITY 1");
            tryExecute("ALTER TABLE " + table + " ADD INDEX IF NOT EXISTS idx_id id TYPE minmax GRANULARITY 1");
            tryExecute("ALTER TABLE " + table + " ADD INDEX IF NOT EXISTS idx_actor_uuid actor_uuid TYPE bloom_filter(0.01) GRANULARITY 4");
            tryExecute("ALTER TABLE " + table + " ADD INDEX IF NOT EXISTS idx_actor_name_lc actor_name_lc TYPE bloom_filter(0.01) GRANULARITY 4");
            tryExecute("ALTER TABLE " + table + " ADD INDEX IF NOT EXISTS idx_source source TYPE set(1024) GRANULARITY 4");
        }

        if (useFeedTable) {
            tryExecute("ALTER TABLE " + qualifiedFeedTable() + " ADD INDEX IF NOT EXISTS idx_target_id target_id TYPE bloom_filter(0.01) GRANULARITY 4");
            tryExecute("ALTER TABLE " + qualifiedFeedTable() + " ADD INDEX IF NOT EXISTS idx_category category TYPE set(64) GRANULARITY 4");
        }

        tryExecute("ALTER TABLE " + qualifiedSplitTable(TableKind.BLOCKS) + " ADD INDEX IF NOT EXISTS idx_block_after block_after TYPE bloom_filter(0.01) GRANULARITY 4");
        tryExecute("ALTER TABLE " + qualifiedSplitTable(TableKind.CONTAINERS) + " ADD INDEX IF NOT EXISTS idx_item_stack item_stack TYPE bloom_filter(0.01) GRANULARITY 4");
        tryExecute("ALTER TABLE " + qualifiedSplitTable(TableKind.ENTITIES) + " ADD INDEX IF NOT EXISTS idx_entity_type entity_type TYPE set(1024) GRANULARITY 4");
        tryExecute("ALTER TABLE " + qualifiedSplitTable(TableKind.ITEMS) + " ADD INDEX IF NOT EXISTS idx_item_stack item_stack TYPE bloom_filter(0.01) GRANULARITY 4");
        tryExecute("ALTER TABLE " + qualifiedSplitTable(TableKind.COMPAT) + " ADD INDEX IF NOT EXISTS idx_entity_type entity_type TYPE set(1024) GRANULARITY 4");
    }

    private void tryExecute(String sql) {
        try {
            execute(sql, timeoutSec());
        } catch (Throwable ignored) {
            // ClickHouse versions differ in index DDL support. Missing index must not disable logging.
        }
    }

    private String qualifiedLegacyTable() {
        return quoteIdent(database) + "." + quoteIdent(legacyTable);
    }

    private String qualifiedFeedTable() {
        return quoteIdent(database) + "." + quoteIdent(tablePrefix + "_feed");
    }

    private String qualifiedSplitTable(TableKind kind) {
        return quoteIdent(database) + "." + quoteIdent(tablePrefix + "_" + kind.suffix);
    }

    private static int timeoutSec() {
        try { return Math.max(1, LoggerConfig.VALUES.clickHouseSelectQueryTimeoutSec.get()); }
        catch (Throwable ignored) { return 15; }
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current != null && current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current == null ? null : current.getMessage();
        return message == null || message.isBlank()
                ? String.valueOf(current == null ? error : current)
                : message;
    }

    private static boolean isAllDimensions(String dim) {
        return dim == null || dim.isBlank() || "*".equals(dim);
    }

    private static boolean isLongOrGlobalQuery(LogQuery q) {
        if (q == null) return false;
        boolean wholeDimension = q.exactPos == null && q.minPos == null && q.maxPos == null;
        boolean interactiveWholeWorld = wholeDimension && q.debugSource != null
                && (q.debugSource.startsWith("gui") || q.debugSource.startsWith("command"));
        return isAllDimensions(q.dim)
                || interactiveWholeWorld
                || (q.untilTs > q.sinceTs && q.untilTs - q.sinceTs >= 30L * 24L * 60L * 60_000L)
                || (q.debugSource != null && q.debugSource.startsWith("rollback"));
    }

    private static int queryTimeoutSec(LogQuery q) {
        if (isLongOrGlobalQuery(q)) {
            try { return Math.max(timeoutSec(), LoggerConfig.VALUES.clickHouseWorldQueryTimeoutSec.get()); }
            catch (Throwable ignored) {}
        }
        return timeoutSec();
    }

    private static String normalizeHttpEndpoint(String configured) {
        String s = configured == null ? "" : configured.trim();
        if (s.startsWith("jdbc:clickhouse:")) s = s.substring("jdbc:clickhouse:".length());
        if (s.startsWith("http://") || s.startsWith("https://")) {
            URI uri = URI.create(s);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            int port = uri.getPort();
            if (host == null || host.isBlank()) throw new IllegalArgumentException("Invalid ClickHouse HTTP URL: " + configured);
            return scheme + "://" + host + (port >= 0 ? ":" + port : "") + "/";
        }
        if (!s.isBlank()) return "http://" + s.replaceAll("/.*$", "") + "/";
        return "http://127.0.0.1:8123/";
    }

    private static String sanitizePrefix(String prefix, String fallbackTable) {
        String s = safeString(prefix).trim();
        if (s.isBlank()) {
            s = safeString(fallbackTable).trim();
            if (s.endsWith("_actions")) s = s.substring(0, s.length() - "_actions".length());
            if (s.isBlank()) s = "avilixlogger";
        }
        if (!s.matches("[A-Za-z_][A-Za-z0-9_]*")) throw new IllegalArgumentException("Unsafe ClickHouse table prefix: " + prefix);
        return s;
    }

    private static String quoteIdent(String value) {
        String s = value == null ? "" : value.trim();
        if (!s.matches("[A-Za-z_][A-Za-z0-9_]*")) throw new IllegalArgumentException("Unsafe ClickHouse identifier: " + value);
        return "`" + s + "`";
    }

    private static void appendConstructionWhere(StringBuilder sql,LogQuery query,String column){
        if(query.constructionId==null)return;
        sql.append(" AND (");boolean first=true;
        for(var kind:CreateContraptionKind.values())if(kind!=CreateContraptionKind.UNKNOWN){
            if(!first)sql.append(" OR ");first=false;
            sql.append("startsWith(").append(column).append(", ").append(sqlString(kind.prefix()+query.constructionId+":")).append(')');
        }sql.append(')');
    }
    private static String sqlString(String s) {
        if (s == null) return "''";
        StringBuilder out = new StringBuilder(s.length() + 8);
        out.append('\'');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '\'' -> out.append("\\'");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\0' -> out.append("\\0");
                default -> out.append(c);
            }
        }
        out.append('\'');
        return out.toString();
    }


    private record TargetInfo(String kind, String id, String shortText) {}

    private static final Pattern BLOCK_NAME_QUOTED = Pattern.compile("Name\\s*:\\s*\\\"([^\\\"]+)\\\"");
    private static final Pattern BLOCK_NAME_BARE = Pattern.compile("Name\\s*:\\s*([a-z0-9_\\-\\.]+:[a-z0-9_\\-\\.]+)");
    private static final Pattern ITEM_ID_QUOTED = Pattern.compile("id\\s*:\\s*\\\"([^\\\"]+)\\\"");
    private static final Pattern ITEM_ID_BARE = Pattern.compile("id\\s*:\\s*([a-z0-9_\\-\\.]+:[a-z0-9_\\-\\.]+)");

    private static TargetInfo targetInfo(LogEntry e) {
        if (e == null || e.type == null) return new TargetInfo("unknown", "", "");
        return switch (e.type) {
            case BLOCK_BREAK -> targetBlock(e.blockBefore, e.extra);
            case BLOCK_PLACE, BLOCK_INTERACT, BLOCK_USE, BLOCK_ENTITY_NBT_CHANGE, CONTAINER_OPEN -> targetBlock(e.blockAfter, e.extra);
            case ME_CRAFT_REQUEST, ME_CRAFT_CANCEL, ME_CRAFT_FINISH -> {
                var job = Ae2CraftingDetails.summary(e);
                yield job == null ? new TargetInfo("other", "", "заказ МЭ")
                        : new TargetInfo(job.kind().equals("i") ? "item" : job.kind().equals("f") ? "fluid" : "resource", job.resource(), job.label());
            }
            case ME_PUT, ME_TAKE -> {
                var transfer = Ae2TransferDetails.summary(e);
                yield transfer == null ? targetItem(e.itemStackNbt, e.count, e.extra)
                        : new TargetInfo(transfer.kind().equals("i") ? "item" : transfer.kind().equals("f") ? "fluid" : "resource", transfer.resource(), transfer.label());
            }
            case CONTAINER_PUT, CONTAINER_TAKE, ME_UPGRADE_CHANGE, ME_FILTER_CHANGE, ME_CELL_CHANGE,
                 ITEM_PICKUP, ITEM_DROP, ITEM_CRAFT, ITEM_TRANSFORM, ITEM_GIFT, ITEM_TRADE, WEAPON_RELOAD, ITEM_SMELT,
                 ITEM_USE, ITEM_USE_START, ITEM_USE_STOP, ITEM_CONSUME, PLANE_PICKUP, TRAIN_SCHEDULE_TAKE, TRAIN_SCHEDULE_PUT -> targetItem(e.itemStackNbt, e.count, e.extra);
            case ENTITY_DEATH, ENTITY_SPAWN, ENTITY_MOUNT, ENTITY_DISMOUNT, ENTITY_CONTAINER_OPEN,
                 ENTITY_INTERACT, ENTITY_ATTACK, WEAPON_KILL, ENTITY_EQUIPMENT_CHANGE, CORPSE_CONTENT_CHANGE, PROJECTILE_SHOOT, PROJECTILE_HIT, ENTITY_OWNER_SET, PLANE_PLACE, PLANE_REMOVE, PLANE_MOUNT ->
                    new TargetInfo("entity", safeString(e.entityType), safeString(e.entityType));
            case EXPERIENCE_CHANGE -> e.blockAfter!=null&&!e.blockAfter.isBlank()?targetBlock(e.blockAfter,e.extra):new TargetInfo("entity",safeString(e.entityType),safeString(e.entityType));
            case MACHINE_STATE_CHANGE, MACHINE_CONTENT_CHANGE -> targetBlock(e.blockAfter, e.extra);
            case PARTY_CHANGE -> new TargetInfo("party", "", safeString(e.extra));
            case PROTECTION_CHANGE, CLAIM_ACTION -> new TargetInfo("protection", "", safeString(e.extra));
            case CHAT_MESSAGE -> new TargetInfo("chat", "", safeString(e.extra));
            case TRAIN_ASSEMBLE, TRAIN_DISASSEMBLE, TRAIN_CONTROL_START, TRAIN_CONTROL_STOP ->
                    new TargetInfo("train", extractExtraName(e.extra, "trainName", "поезд"), safeString(e.extra));
            case PLAYER_DEATH, PLAYER_JOIN, PLAYER_LEAVE, PLAYER_DIMENSION_CHANGE, PLAYER_RESPAWN, GUI_OPEN ->
                    new TargetInfo("player", safeString(e.actorName), safeString(e.actorName));
            default -> new TargetInfo("other", "", safeString(e.extra));
        };
    }

    private static TargetInfo targetBlock(String snbt, String fallback) {
        String id = extractBlockId(snbt);
        if (id == null || id.isBlank()) id = extractBlockId(fallback);
        if (id == null) id = "";
        return new TargetInfo("block", id, id);
    }

    private static TargetInfo targetItem(String snbt, int count, String fallback) {
        String id = extractItemId(snbt);
        if (id == null || id.isBlank()) id = extractItemId(fallback);
        if (id == null) id = "";
        return new TargetInfo("item", id, id + (count > 0 ? " x" + count : ""));
    }

    private static String extractBlockId(String s) {
        if (s == null || s.isBlank()) return null;
        String trimmed = s.trim();
        if (!trimmed.startsWith("{") && trimmed.contains(":") && !trimmed.contains(" ")) return trimmed;
        var m = BLOCK_NAME_QUOTED.matcher(trimmed);
        if (m.find()) return m.group(1);
        m = BLOCK_NAME_BARE.matcher(trimmed);
        if (m.find()) return m.group(1);
        return null;
    }

    private static String extractItemId(String s) {
        if (s == null || s.isBlank()) return null;
        var m = ITEM_ID_QUOTED.matcher(s);
        if (m.find()) return m.group(1);
        m = ITEM_ID_BARE.matcher(s);
        if (m.find()) return m.group(1);
        return null;
    }

    private static String minimalItemSnbt(String id, int count) {
        if (id == null || id.isBlank()) return "";
        int c = Math.max(1, count);
        return "{id:\"" + id.replace("\"", "") + "\",Count:" + c + "b}";
    }

    private static String extractExtraName(String extra, String key, String fallback) {
        if (extra == null || key == null) return fallback;
        try {
            String needle = "\"" + key + "\":\"";
            int i = extra.indexOf(needle);
            if (i < 0) return fallback;
            int p = i + needle.length();
            int end = extra.indexOf('"', p);
            if (end <= p) return fallback;
            return extra.substring(p, end);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static int floorDiv(int value, int div) { return Math.floorDiv(value, div); }

    private static String safeString(String s) { return s == null ? "" : s; }
    private static String urlEncode(String s) { return URLEncoder.encode(safeString(s), StandardCharsets.UTF_8); }
    private static String nullIfBlank(String s) { return s == null || s.isBlank() ? null : s; }

    private static long getLong(JsonObject o, String key) {
        try { return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsLong() : 0L; }
        catch (Throwable ignored) { return 0L; }
    }

    private static long getRequiredLong(JsonObject o, String key) {
        if (o == null || !o.has(key) || o.get(key).isJsonNull()) {
            throw new IllegalArgumentException("Missing numeric ClickHouse field: " + key);
        }
        return o.get(key).getAsLong();
    }

    private static String getString(JsonObject o, String key) {
        try { return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : ""; }
        catch (Throwable ignored) { return ""; }
    }

    private static UUID parseUuid(String s) {
        if (s == null || s.isBlank()) return null;
        try { return UUID.fromString(s); }
        catch (Throwable ignored) { return null; }
    }

    private static List<LogEntry> coalesceBatch(List<LogEntry> in) {
        // HTTP batching already amortizes I/O. Each captured action must keep its own id,
        // timestamp, quantity and source; equal item deltas are not duplicate actions.
        return in;
    }
    private static boolean isBlank(String s) { return s == null || s.isBlank(); }
}
