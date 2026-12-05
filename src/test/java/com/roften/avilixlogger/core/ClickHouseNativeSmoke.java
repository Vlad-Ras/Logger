package com.roften.avilixlogger.core;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.roften.avilixlogger.LoggerConfig;
import com.roften.avilixlogger.net.ClientReportPayloads;
import net.neoforged.fml.config.IConfigSpec;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Runs against an isolated, real ClickHouse instance; no AuthCore bypass or Minecraft world. */
public final class ClickHouseNativeSmoke {
    private ClickHouseNativeSmoke() {}
    private static void verifyChronologicalSearch(ClickHouseLogStorage db) throws Exception {
        String source="logger:chronological-native:"+UUID.randomUUID();long now=System.currentTimeMillis();
        var later=AsyncPipelineTest.row("later");later.type=ActionType.BLOCK_PLACE;later.dim="minecraft:overworld";later.source=source;later.ts=now;LogIdGenerator.ensure(later);
        var first=AsyncPipelineTest.row("first");first.type=ActionType.BLOCK_PLACE;first.dim=later.dim;first.source=source;first.ts=now-60_000;LogIdGenerator.ensure(first);
        var tie=AsyncPipelineTest.row("tie");tie.type=ActionType.BLOCK_PLACE;tie.dim=later.dim;tie.source=source;tie.ts=first.ts;LogIdGenerator.ensure(tie);
        db.appendBatch("native-time-"+UUID.randomUUID(),List.of(later,first,tie));
        for(boolean details:List.of(false,true)){
            var q=new LogQuery();q.dim="*";q.sourcePrefix=source;q.chronological=true;q.sinceTs=first.ts;q.untilTs=now;q.limit=2;q.requireDetails=details;
            var page=db.query(q);check(page.size()==2&&page.get(0).id==first.id&&page.get(1).id==tie.id,"SQL From time did not start at boundary/tie");
            q.afterId=tie.id;q.cursorTs=tie.ts;page=db.query(q);
            check(page.size()==1&&page.getFirst().id==later.id,"SQL time cursor used ID order or lost a clock-adjusted row");
            q.afterId=0;q.exactIds=new long[]{first.id,tie.id};page=db.query(q);
            check(page.size()==2&&page.stream().noneMatch(e->e.id==later.id),"exact selected-ID read broadened");
        }
        System.out.println("CHRONOLOGICAL_SEARCH_NATIVE_OK: real feed/details, From boundary, equal timestamps, clock-adjusted IDs and exact selection");
    }
    private static void verifyGuiCalendarBounds(ClickHouseLogStorage db) throws Exception {
        var zone = java.time.ZoneId.of("Europe/Moscow");
        var now = java.time.ZonedDateTime.of(2026, 11, 14, 12, 0, 0, 0, zone);
        var day = java.time.LocalDate.of(2026, 11, 11);
        long midnight = day.atStartOfDay(zone).toInstant().toEpochMilli();
        long lower = midnight + (14 * 60 + 30) * 60_000L;
        long rangeStart = midnight + (22 * 60 + 11) * 60_000L;
        long rangeEnd = rangeStart + 119_999L;
        String source = "native:gui-calendar:" + UUID.randomUUID();
        var rows = new ArrayList<LogEntry>();
        for (long time : new long[]{midnight - 1, midnight, lower - 1, lower, rangeStart - 1, rangeStart,
                rangeStart + 500, rangeEnd, rangeEnd + 1, midnight + 86_400_000L}) {
            var entry = AsyncPipelineTest.row("calendar boundary");
            entry.dim = "minecraft:overworld";
            entry.type = ActionType.BLOCK_PLACE;
            entry.source = source;
            entry.x = 32; entry.y = 70; entry.z = 32;
            entry.ts = time;
            rows.add(entry);
        }
        db.appendBatch(source, rows.reversed());

        var since = com.roften.avilixlogger.net.GuiTimeFilter.parse("11.11.2026 14:30", now);
        var range = com.roften.avilixlogger.net.GuiTimeFilter.parse("11.11.2026 22:11..11.11.2026 22:12", now);
        for (boolean details : List.of(false, true)) {
            var q = new LogQuery();
            q.dim = "minecraft:overworld";
            q.minPos = new net.minecraft.core.BlockPos(0, 0, 0);
            q.maxPos = new net.minecraft.core.BlockPos(100, 120, 100);
            q.includeIntersectingClaims = true;
            q.sourcePrefix = source;
            q.requireDetails = details;
            new com.roften.avilixlogger.net.GuiFilters(1, 1, 0, -1, -1, "", "", "", "",
                    since.since(), since.until(), "").applyTime(q, now.toInstant().toEpochMilli());
            var page = GuiPageLoader.load(db, q, 1, false, () -> false, null);
            check(page.entries().size() == 2 && page.entries().getFirst().ts == lower,
                    "14:30 lookup did not start at 14:30");
            new com.roften.avilixlogger.net.GuiFilters(1, 1, 0, -1, -1, "", "", "", "",
                    range.since(), range.until(), "").applyTime(q, now.toInstant().toEpochMilli());
            var window = GuiPageLoader.load(db, q, 10, true, () -> false, batch -> false);
            check(window.entries().stream().map(row -> row.ts).toList().equals(List.of(rangeStart, rangeStart + 500, rangeEnd)),
                    "22:11–22:12 lookup included an adjacent date or lost a boundary");
        }
        System.out.println("GUI_CALENDAR_BOUNDS_NATIVE_OK: exact dates through GUI filters, bounded spatial SQL and chronological pages");
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        String endpoint = System.getenv("AVILIX_CI_CLICKHOUSE_URL");
        if (endpoint == null || endpoint.isBlank())
            throw new IllegalStateException("Real ClickHouse URL required; mock HTTP is not an acceptance test");
        String user = System.getenv().getOrDefault("AVILIX_CI_CLICKHOUSE_USER", "avilix_ci");
        String password = System.getenv().getOrDefault("AVILIX_CI_CLICKHOUSE_PASSWORD", "");
        var config = CommentedConfig.inMemory();
        LoggerConfig.SPEC.correct(config);
        config.set(List.of("clickhouse", "url"), endpoint);
        config.set(List.of("clickhouse", "user"), user);
        config.set(List.of("clickhouse", "password"), password);
        config.set(List.of("clickhouse", "database"), "avilixlogger_ci");
        config.set(List.of("clickhouse", "schemaMode"), "split");
        config.set(List.of("clickhouse", "storeRollbackDetails"), true);
        config.set(List.of("clickhouse", "storeNonRollbackDetails"), false);
        config.set(List.of("clickhouse", "detailMode"), "minimal");
        var ctor = Class.forName("net.neoforged.fml.config.LoadedConfig")
                .getDeclaredConstructor(CommentedConfig.class, Path.class, net.neoforged.fml.config.ModConfig.class);
        ctor.setAccessible(true);
        LoggerConfig.SPEC.acceptConfig((IConfigSpec.ILoadedConfig)ctor.newInstance(config, null, null));
        String prefix = "avilix_native_ci:" + UUID.randomUUID() + ":";
        var block = AsyncPipelineTest.row("native-ClickHouse-block");
        block.dim = "minecraft:overworld";
        block.type = ActionType.BLOCK_PLACE;
        block.source = prefix + "block";
        block.x = 12345;
        block.y = 80;
        block.z = -12345;
        block.blockBefore = "minecraft:air";
        block.blockAfter = "minecraft:stone";
        block.beBefore = "{CI:0}";
        block.beAfter = "{CI:1}";
        var item = AsyncPipelineTest.row("native-ClickHouse-item");
        item.dim = block.dim;
        item.type = ActionType.CONTAINER_PUT;
        item.source = prefix + "item";
        item.x = block.x;
        item.y = block.y;
        item.z = block.z;
        item.itemStackNbt = "{id:\"minecraft:diamond\",count:3}";
        item.count = 3;
        var weapons=new java.util.ArrayList<LogEntry>();
        String weaponPrefix="mod:scguns:native:"+UUID.randomUUID()+":";
        for(var type:List.of(ActionType.PROJECTILE_SHOOT,ActionType.PROJECTILE_HIT,ActionType.WEAPON_KILL,ActionType.WEAPON_RELOAD,ActionType.PLAYER_DEATH)){
            var weapon=AsyncPipelineTest.row("native-weapon-"+type);weapon.type=type;weapon.dim=block.dim;weapon.source=weaponPrefix+type;
            weapon.actorUuid=UUID.randomUUID();weapon.actorName="NativeWeaponActor";
            weapon.beAfter="{Kind:'WeaponCombat',Version:1,Provider:'scguns',Phase:'test',ActorPose:{Dimension:'minecraft:overworld',X:-2.125d,Y:70.25d,Z:9.875d,Yaw:29.25f,Pitch:-23.5f,EyeY:71.87d}}";
            weapons.add(weapon);
        }
        var mechanism=new net.minecraft.nbt.CompoundTag();mechanism.putString("Kind","turret");mechanism.putString("Block","scguns:shotgun_turret");mechanism.putString("Dimension",block.dim);
        mechanism.putInt("X",-3);mechanism.putInt("Y",70);mechanism.putInt("Z",9);mechanism.putUUID("Owner",UUID.randomUUID());mechanism.putString("OwnerName","NativeTurretOwner");
        var turretWeapon=new net.minecraft.nbt.CompoundTag();turretWeapon.putString("id","scguns:shotgun_turret");turretWeapon.putInt("count",1);
        var turretShot=new WeaponCombatTrace.Shot(UUID.randomUUID(),System.currentTimeMillis(),null,"Турель",null,"scguns:shotgun_turret","scguns:shotgun_turret",
                new WeaponCombatTrace.Pose(block.dim,-2.125,70.25,9.875,29.25f,-23.5f,70.25),turretWeapon,mechanism);
        var turret=WeaponCombatAudit.entry(turretShot,ActionType.WEAPON_KILL,"kill",null,null);turret.source=weaponPrefix+"turret";turret.materializeSnapshots();weapons.add(turret);
        var setting=com.roften.avilixlogger.compat.blockpack.BlockPackGiftAudit.capture(new com.roften.avilixlogger.compat.blockpack.BlockPackGiftAudit.Actor(UUID.randomUUID(),"NativeGiftActor",block.dim,7,80,9),true,false);setting.materializeSnapshots();
        var interaction=AsyncPipelineTest.row("native-block-interaction");interaction.type=ActionType.BLOCK_INTERACT;interaction.dim=block.dim;interaction.source="player:native_wrench_setting";
        interaction.actorUuid=UUID.randomUUID();interaction.actorName="NativeStateActor";interaction.x=-37;interaction.y=103;interaction.z=61;
        interaction.blockBefore="{Name:'minecraft:oak_trapdoor',Properties:{open:'false'}}";interaction.blockAfter="{Name:'minecraft:oak_trapdoor',Properties:{open:'true'}}";

        var buyer=new ItemTransactionAudit.Party(UUID.randomUUID(),"NativeReceiptBuyer","minecraft:player",block.dim,-3,80,4);
        var seller=new ItemTransactionAudit.Party(UUID.randomUUID(),"NativeReceiptSeller","bf_blockpack:wandering_trader",block.dim,19,75,-22);
        var receipts=List.of(ItemTransactionAudit.gift(buyer,ItemTransactionAuditTest.stack("bf_blockpack:guide_book",1),1,null,true),ItemTransactionAudit.trade(buyer,seller,ItemTransactionAuditTest.stack("minecraft:emerald",3),ItemTransactionAuditTest.stack("minecraft:diamond",1),ItemTransactionAuditTest.stack("bf_blockpack:workbench",2),2));for(var receipt:receipts)receipt.materializeSnapshots();
        var conversion=AsyncPipelineTest.row("native-conversion");conversion.type=ActionType.ITEM_TRANSFORM;conversion.dim=block.dim;conversion.source="mod:chipped:workbench";
        conversion.playerInvBefore="{Items:[{Slot:0,id:'minecraft:stone',count:2}]}";conversion.playerInvAfter="{Items:[{Slot:0,id:'chipped:carved_stone',count:2}]}";
        var textEdit=SupplementariesTextAuditTest.record();
        var display=SupplementariesAutomationAuditTest.record();
        var meTransfers=List.of(Ae2TransferDetailsTest.record("i",Long.MAX_VALUE), Ae2TransferDetailsTest.record("f",1234567890123L), Ae2TransferDetailsTest.record("g",918273645L), Ae2TransferDetailsTest.device(), Ae2TransferDetailsTest.remote());
        for(var transfer:meTransfers)transfer.materializeSnapshots();
        var meConfigurations=List.of(Ae2ConfigurationDetailsTest.record(ActionType.ME_FILTER_CHANGE), Ae2ConfigurationDetailsTest.record(ActionType.ME_UPGRADE_CHANGE), Ae2ConfigurationDetailsTest.record(ActionType.ME_CELL_CHANGE), Ae2ConfigurationDetailsTest.record(ActionType.ME_SETTING_CHANGE));
        for(var change:meConfigurations)change.materializeSnapshots();
        var meJobs=List.of(Ae2CraftingDetailsTest.record("i","accepted"), Ae2CraftingDetailsTest.record("f","rejected"), Ae2CraftingDetailsTest.record("g","cancelled"), Ae2CraftingDetailsTest.record("i","finished"), Ae2CraftingDetailsTest.cpuCancellation(false), Ae2CraftingDetailsTest.cpuCancellation(true), Ae2CraftingDetailsTest.linkCancellation(false), Ae2CraftingDetailsTest.linkCancellation(true));
        for(var job:meJobs)job.materializeSnapshots();
        List<LogEntry> pressureRows=List.of();
        var releaseStorage=ReleaseStorageEvidence.rows();
        UUID reportPlayer = UUID.randomUUID();
        UUID offlineReportPlayer = UUID.randomUUID();
        UUID legacyReportPlayer = UUID.randomUUID();
        Instant reportTime = Instant.ofEpochMilli(System.currentTimeMillis());
        var report = ClientReportPayloads.collect(0,
                List.of(new ClientReportPayloads.Mod("create", "6.0.10", "Create", "a5".repeat(32))),
                List.of("file/Пак\" v1.zip"), java.util.Map.of("file/Пак\" v1.zip", "f5".repeat(32)));
        ClickHouseLogStorage db = null;
        try {
            seedLegacyClientReport(endpoint, user, password, legacyReportPlayer, reportTime.minus(Duration.ofHours(2)));
            db = new ClickHouseLogStorage();
            db.appendBatch("native-" + UUID.randomUUID(), List.of(block, item));
            db.storeClientReport(reportPlayer, new ClickHouseLogStorage.ClientReport("NativeAudit", reportTime, report));
            db.storeClientReport(reportPlayer, new ClickHouseLogStorage.ClientReport("EarlierAudit",
                    reportTime.minusMillis(1), new ClientReportPayloads.Report(0, List.of(), List.of(), false)));
            db.storeClientReport(offlineReportPlayer, new ClickHouseLogStorage.ClientReport("OfflineAudit",
                    reportTime.minus(Duration.ofDays(8)), report));
            db.shutdown();db=null;
            // Reproduce an existing split installation that predates weapon evidence columns.
            // This fixture touches only the explicitly named isolated CI database on loopback.
            seedOldWeaponSchema(endpoint,user,password);
            db = new ClickHouseLogStorage();
            verifyClientReportRetention(db, endpoint, user, password, reportPlayer, offlineReportPlayer,
                    legacyReportPlayer, reportTime, report);
            verifyClientReportHistory(db, reportTime, report);
            db.appendBatch("native-weapons-"+UUID.randomUUID(),weapons);
            db.appendBatch("native-setting-"+UUID.randomUUID(),List.of(setting));verifySetting(db,setting);
            db.appendBatch("native-interaction-"+UUID.randomUUID(),List.of(interaction));verifyInteraction(db,interaction);
            db.appendBatch("release-storage-"+UUID.randomUUID(),releaseStorage);ReleaseStorageEvidence.verify(db,releaseStorage);
            verifyReceipts(db,receipts);verifyConversion(db,conversion);verifyTextEdit(db,textEdit);verifyDisplay(db,display);
            verifyChunkSearch(db);verifyChronologicalSearch(db);
            verifyWeapons(db,weapons); verifyMeTransfers(db,meTransfers); verifyMeConfigurations(db,meConfigurations); verifyMeJobs(db,meJobs);
            pressureRows=journalPressure(db);verifyJournalPressure(db,pressureRows);
            check(block.id > 0 && item.id > 0 && block.id != item.id, "IDs missing after insertion");

            var detail = new LogQuery();
            detail.dim = block.dim;
            detail.sourcePrefix = prefix;
            detail.sinceTs = block.ts - 1000;
            detail.untilTs = System.currentTimeMillis() + 10000;
            detail.limit = 100;
            detail.requireDetails = true;
            verifyDetails(db.queryReverse(detail), block, item);

            var feed = detail.copy();
            feed.requireDetails = false;
            check(db.queryReverse(feed).stream().anyMatch(e -> e.id == block.id),
                    "Native ClickHouse lightweight GUI feed cannot find acknowledged block");

            db.shutdown();
            db = new ClickHouseLogStorage();
            verifyDetails(db.queryReverse(detail), block, item);
            ReleaseStorageEvidence.verify(db,releaseStorage);
            verifyChunkSearch(db);verifyChronologicalSearch(db);
            verifyWeapons(db,weapons);
            verifySetting(db,setting);
            verifyInteraction(db,interaction);
            verifyReceipts(db,receipts);verifyConversion(db,conversion);verifyTextEdit(db,textEdit);verifyDisplay(db,display);
            verifyJournalPressure(db,pressureRows); verifyMeTransfers(db,meTransfers); verifyMeConfigurations(db,meConfigurations); verifyMeJobs(db,meJobs);
            db.shutdown();db=null;
            for(boolean useFeed:new boolean[]{true,false}) {
                config.set(List.of("clickhouse","useFeedTable"),useFeed);
                LoggerConfig.SPEC.acceptConfig((IConfigSpec.ILoadedConfig)ctor.newInstance(config,null,null));
                db = new ClickHouseLogStorage();
                verifyPlayerDeathFeed(db, useFeed);
                verifyGuiCalendarBounds(db);
                db.shutdown();
                db = null;
            }
            config.set(List.of("clickhouse", "schemaMode"), "legacy");
            LoggerConfig.SPEC.acceptConfig((IConfigSpec.ILoadedConfig) ctor.newInstance(config, null, null));
            db = new ClickHouseLogStorage();
            verifyGuiCalendarBounds(db);
            db.shutdown();
            db = null;
            System.out.println("CLICKHOUSE_NATIVE_OK: old split schema migration, exact details, GUI feed, acknowledged insert, restart; player v1 and turret v2 shot/hit/kill/reload/player-death evidence survives detail pruning and exact ID lookup");
        } finally {
            if (db != null) db.shutdown();
            LoggerConfig.SPEC.acceptConfig(null);
        }
    }

    private static void verifyPlayerDeathFeed(ClickHouseLogStorage db,boolean useFeed)throws Exception {
        var now=java.time.ZonedDateTime.of(2026,11,3,21,0,0,0,java.time.ZoneId.of("Europe/Moscow"));
        var minute=com.roften.avilixlogger.net.GuiTimeFilter.parse(com.roften.avilixlogger.net.GuiTimeFilter.form(com.roften.avilixlogger.net.GuiTimeFilter.Mode.MINUTE,"03.11.2026","13:32","","",now),now);
        var source="native:death-feed:"+UUID.randomUUID();
        var context=new com.google.gson.JsonObject();context.addProperty("Version",1);context.addProperty("Message","Death message");context.addProperty("DamageType","minecraft:explosion");context.addProperty("MessageId","explosion");
        context.addProperty("WeaponName","Именной незеритовый меч "+"длинное имя ".repeat(80));context.addProperty("WeaponCustomName",true);
        for(String role:List.of("Victim","Responsible")){var identity=new com.google.gson.JsonObject();identity.addProperty("Type","minecraft:player");identity.addProperty("Name",role.equals("Victim")?"DeathVictim":"DeathKiller");context.add(role,identity);}
        var envelope=new com.google.gson.JsonObject();envelope.add("AvilixDeath",context);
        var death=AsyncPipelineTest.row("native-death-feed");death.type=ActionType.PLAYER_DEATH;death.source=source;death.ts=minute.since()+123;death.dim="minecraft:overworld";death.actorName="DeathVictim";death.extra=envelope.toString();
        var kill=death.copyForQueue();kill.id=0;kill.type=ActionType.PLAYER_KILL;kill.actorName="DeathKiller";kill.ts=minute.until();
        var later=AsyncPipelineTest.row("native-death-later");later.type=ActionType.BLOCK_PLACE;later.source=source;later.dim=death.dim;later.ts=minute.since()+16*60_000;later.blockBefore="minecraft:air";later.blockAfter="minecraft:stone";
        db.appendBatch("death-feed-"+UUID.randomUUID(),List.of(death,kill,later));
        var q=new LogQuery();q.dim="*";q.sinceTs=minute.since();q.untilTs=minute.until();q.sourcePrefix=source;q.limit=10;
        var all=db.queryReverse(q);
        check(all.size()==2&&all.stream().anyMatch(e->e.type==ActionType.PLAYER_DEATH)&&all.stream().anyMatch(e->e.type==ActionType.PLAYER_KILL),"ALL lost death/kill or admitted 13:48; feed="+useFeed);
        for(var row:all){check(row.extra.equals(death.extra)&&DeathLogDetails.message(row)!=null,"death JSON truncated in general feed; feed="+useFeed);}
        q.actorName="DeathVictim";check(db.queryReverse(q).size()==1,"player death lookup lost actor");q.actorName=null;
        q.requireDetails=true;check(db.queryReverse(q).size()==2,"minimal policy erased death receipts");q.requireDetails=false;
        q.untilTs=now.toInstant().toEpochMilli();check(db.queryReverse(q).size()==3,"since search wrongly excluded later records");
        var visible = q.copy();
        visible.guiVisibility = GuiEventVisibility.ALL_VISIBLE.toggle(29);
        visible.chronological = true;
        visible.limit = 1;
        for (boolean details : List.of(false, true)) {
            visible.requireDetails = details;
            var visibleRows = db.query(visible);
            check(visibleRows.size()==1 && visibleRows.getFirst().id==later.id,
                    "GUI exclusions must run before LIMIT; feed="+useFeed+", details="+details);
        }
        visible.guiVisibility = GuiEventVisibility.ALL_VISIBLE.toggle(ActionType.BLOCK_PLACE);
        check(db.queryReverse(visible).stream().allMatch(row -> row.type != ActionType.BLOCK_PLACE),
                "individual event remained visible");
        check(db.queryReverse(q).size()==3,"GUI visibility affected a normal journal query");

        String fixture = "ux_visibility_" + UUID.randomUUID().toString().replace("-", "");
        var modRow = AsyncPipelineTest.row("native-visibility-mod");
        modRow.type = ActionType.BLOCK_PLACE;
        modRow.dim = "minecraft:overworld";
        modRow.source = "mod:" + fixture;
        var addOn = modRow.copyForQueue();
        addOn.id = 0;
        addOn.source += "_addon:observe";
        db.appendBatch(fixture, List.of(modRow, addOn));
        var modQuery = new LogQuery();
        modQuery.dim = "*";
        modQuery.untilTs = Long.MAX_VALUE;
        modQuery.sourcePrefix = modRow.source;
        modQuery.limit = 5;
        modQuery.guiVisibility = GuiEventVisibility.ALL_VISIBLE.toggleMod(fixture);
        var modVisible = db.queryReverse(modQuery);
        check(modVisible.size() == 1 && modVisible.getFirst().id == addOn.id, "SQL visibility hid an unrelated mod or leaked legacy source");

        var modBreak = modRow.copyForQueue();
        modBreak.id = 0;
        modBreak.type = ActionType.BLOCK_BREAK;
        db.appendBatch("scoped-visibility-" + UUID.randomUUID(), List.of(modBreak));
        modQuery.guiVisibility = GuiEventVisibility.ALL_VISIBLE.toggle(new GuiEventVisibility.ModAction(fixture, ActionType.BLOCK_PLACE));
        for (boolean details : List.of(false, true)) {
            modQuery.requireDetails = details;
            var scoped = db.queryReverse(modQuery);
            check(scoped.size() == 2 && scoped.stream().anyMatch(row -> row.id == modBreak.id)
                    && scoped.stream().anyMatch(row -> row.id == addOn.id),
                    "scoped SQL visibility excluded a different action or mod");
        }

        var state = AsyncPipelineTest.row("native-visibility-system");
        state.type = ActionType.BLOCK_PLACE;
        state.dim = "minecraft:overworld";
        state.source = GuiEventVisibility.UNATTRIBUTED;
        state.extra = BlockChangeDetails.STATE_ONLY_PREFIX + "minecraft:wheat";
        state.blockBefore = "{Name:'minecraft:wheat',Properties:{age:'1'}}";
        state.blockAfter = "{Name:'minecraft:wheat',Properties:{age:'2'}}";
        var playerPlacement = state.copyForQueue();
        playerPlacement.id = 0;
        playerPlacement.extra = "setBlock minecraft:wheat";
        playerPlacement.blockBefore = "{Name:'minecraft:air'}";
        playerPlacement.source = "player:place_block";
        db.appendBatch("system-visibility-" + UUID.randomUUID(), List.of(state, playerPlacement));
        var systemQuery = new LogQuery();
        systemQuery.dim = "*";
        systemQuery.untilTs = Long.MAX_VALUE;
        systemQuery.exactIds = new long[]{state.id, playerPlacement.id};
        systemQuery.limit = 5;
        for (boolean details : List.of(false, true)) {
            systemQuery.requireDetails = details;
            var unfiltered = db.queryReverse(systemQuery);
            check(unfiltered.size() == 2 && unfiltered.stream().anyMatch(r -> r.id == state.id
                            && BlockChangeDetails.isStateOnlyPlacement(r)),
                    "state-only label marker was lost in feed/detail roundtrip");
            var filtered = systemQuery.copy();
            filtered.guiVisibility = GuiEventVisibility.ALL_VISIBLE.toggleSource(GuiEventVisibility.UNATTRIBUTED);
            var rows = db.queryReverse(filtered);
            check(rows.size() == 1 && rows.getFirst().id == playerPlacement.id && !BlockChangeDetails.isStateOnlyPlacement(rows.getFirst()),
                    "system source filter hid an ordinary placement or leaked system rows");
        }

        if(useFeed) {
            var observation=AsyncPipelineTest.row("native-feed-only-position");observation.type=ActionType.BLOCK_INTERACT;observation.source="native:feed-only-position:"+UUID.randomUUID();
            observation.dim="minecraft:the_nether";observation.x=-1020;observation.y=15;observation.z=-820;observation.blockAfter="minecraft:chest";
            db.appendBatch("feed-only-position-"+UUID.randomUUID(),List.of(observation));
            var only=new LogQuery();only.exactId=observation.id;only.untilTs=Long.MAX_VALUE;only.requireDetails=true;only.limit=1;
            check(db.query(only).isEmpty(),"observation fixture unexpectedly has heavy details");
            var position=EntryPositionResolver.resolve(db,observation.id);
            check(position!=null&&position.dimension().equals(observation.dim)&&position.x()==-1020&&position.y()==15&&position.z()==-820,"actual feed-only teleport lookup failed");
            System.out.println("ENTRY_POSITION_FEED_CLICKHOUSE_OK: selected Nether coordinates resolve without optional detail rows");
        }
        System.out.println("PLAYER_DEATH_FEED_TIME_CLICKHOUSE_OK: all types, long structured cause, player lookup, exact 13:32 minute and inclusive bounds, since includes 13:48; minimal mode, feed="+useFeed);
    }

    private static void verifyChunkSearch(ClickHouseLogStorage db)throws Exception {
        var claim=AsyncPipelineTest.row("native-chunk-spatial");claim.type=ActionType.CLAIM_ACTION;claim.dim="minecraft:overworld";claim.x=16;claim.y=0;claim.z=16;
        claim.source="mod:openpartiesandclaims:native:"+UUID.randomUUID()+":";
        claim.beAfter="{Provider:'openpartiesandclaims',Dimension:'minecraft:overworld',ChunkX:1,ChunkZ:1,Claimed:1b}";
        var normal=claim.copyForQueue();normal.id=0;normal.type=ActionType.BLOCK_PLACE;normal.x=31;normal.z=31;
        db.appendBatch("native-spatial-"+UUID.randomUUID(),List.of(claim,normal));
        var q=new LogQuery();q.dim=claim.dim;q.sourcePrefix=claim.source;q.includeIntersectingClaims=true;
        q.minPos=new net.minecraft.core.BlockPos(30,79,30);q.maxPos=new net.minecraft.core.BlockPos(32,81,32);
        for(boolean details:List.of(false,true)){q.requireDetails=details;var rows=db.queryReverse(q);check(rows.size()==1&&rows.getFirst().id==claim.id,"standing in chunk did not find claim, or ignored height for ordinary blocks");}
        q.includeIntersectingClaims=false;check(db.queryReverse(q).isEmpty(),"rollback/block scope was widened");
        q.includeIntersectingClaims=true;ChunkLogSearch.radius(q,new net.minecraft.core.BlockPos(31,180,31),0,0);
        check(db.queryReverse(q).stream().anyMatch(row->row.id==claim.id),"OPAC zero-chunk radius missing current chunk");
        System.out.println("CLICKHOUSE_CHUNK_SEARCH_OK: current chunk, synthetic y=0, feed/details, unchanged ordinary block/rollback bounds");
    }

    private static void verifyMeJobs(ClickHouseLogStorage db,List<LogEntry> rows)throws Exception {
        for(var expected:rows) {
            var q=new LogQuery();q.exactId=expected.id;q.requireDetails=true;q.limit=1;
            if(expected.id==0) db.appendBatch("native-me-job-"+UUID.randomUUID(),List.of(expected));
            q.exactId=expected.id;var details=db.query(q);check(details.size()==1,"job exact ID missing");var read=details.getFirst();
            check(read.type==expected.type && read.extra.equals(expected.extra) && expected.beAfter.equals(read.beAfter)
                    &&Objects.equals(expected.itemStackNbt,read.itemStackNbt)&&Ae2CraftingDetails.context(read)!=null
                    &&Objects.equals(read.actorUuid,expected.actorUuid)&&(expected.actorName==null?(read.actorName==null||read.actorName.isBlank()):read.actorName.equals(expected.actorName))&&read.dim.equals(expected.dim)
                    &&read.x==expected.x&&read.y==expected.y&&read.z==expected.z&&read.source.equals(expected.source),"job details/actor/address/key/outcome lost in minimal mode");
            q.requireDetails=false;var feed=db.query(q);check(feed.size()==1&&Ae2CraftingDetails.summary(feed.getFirst()).equals(Ae2CraftingDetails.summary(expected))
                    &&Ae2CraftingDetails.summary(feed.getFirst()).label().contains(Long.toString(Long.MAX_VALUE)),"job feed lost exact long/outcome");
        }
        System.out.println("AE2_CRAFTING_CLICKHOUSE_OK: accepted/refused/cancelled/finished planned long outputs, full key, actor, CPU/job identity, linked/CPU/CPU-link/missing requester neutral and CPU-menu player cancellation/failure details and exact feed/details survive minimal mode and reopened connection");
    }

    private static List<LogEntry> journalPressure(ClickHouseLogStorage database)throws Exception{
        var directory=java.nio.file.Files.createTempDirectory("avilix-real-journal-pressure");PendingLogStorage pending=null;Thread producer=null;
        var rows=new java.util.ArrayList<LogEntry>();for(int i=0;i<3;i++){var row=SupplementariesAutomationAuditTest.record();row.extra="native journal pressure "+i;rows.add(row);}
        try{
            pending=new PendingLogStorage(directory,2,1024*1024,1000,60_000);var target=pending;
            var task=new java.util.concurrent.FutureTask<Void>(()->{for(var row:rows)target.append(row);return null;});
            producer=new Thread(task,"real-clickhouse-pressure-producer");producer.setDaemon(true);producer.start();task.get(5,java.util.concurrent.TimeUnit.SECONDS);
            pending.shutdown();pending=null;
            // A final partial batch is durable even when the sender is stopped. Replay real files.
            pending=new PendingLogStorage(directory,2,1024*1024,1000,60_000);pending.setDelegate(database);
            check(pending.awaitVisible(System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(15)),"real journal replay did not become visible");
            check(!new DiskLogJournal(directory).hasPending(),"real acknowledgment did not remove journal files");return List.copyOf(rows);
        }finally{
            if(pending!=null)pending.shutdown();if(producer!=null)producer.join(5000);
            try(var paths=java.nio.file.Files.walk(directory)){for(var file:paths.sorted(java.util.Comparator.reverseOrder()).toList())java.nio.file.Files.deleteIfExists(file);}
        }
    }
    private static void verifyJournalPressure(ClickHouseLogStorage db,List<LogEntry> rows){
        check(rows.size()==3,"real pressure fixture did not submit all rows");
        for(var expected:rows){var q=new LogQuery();q.type=expected.type;q.exactId=expected.id;q.untilTs=Long.MAX_VALUE;q.requireDetails=true;q.limit=2;var read=db.query(q);
            check(read.size()==1&&read.getFirst().id==expected.id&&expected.beBefore.equals(read.getFirst().beBefore)&&expected.beAfter.equals(read.getFirst().beAfter)&&expected.extra.equals(read.getFirst().extra)&&read.getFirst().actorUuid==null&&expected.actorName.equals(read.getFirst().actorName)&&expected.source.equals(read.getFirst().source)&&expected.dim.equals(read.getFirst().dim)&&expected.x==read.getFirst().x&&expected.y==read.getFirst().y&&expected.z==read.getFirst().z&&expected.blockBefore.equals(read.getFirst().blockBefore)&&expected.blockAfter.equals(read.getFirst().blockAfter),"real journal pressure/replay lost or duplicated payload/attribution by exact ID");
            q.requireDetails=false;check(db.query(q).size()==1,"real journal replay duplicated/lost exact ID in GUI feed");}
        System.out.println("JOURNAL_PRESSURE_CLICKHOUSE_OK: saturated partial batch, durable shutdown/restart replay, acknowledged visibility, exact IDs/full payload/actor survive real ClickHouse and database reopen");
    }
    private static void verifyMeTransfers(ClickHouseLogStorage db,List<LogEntry> rows) throws Exception {
        if(rows.getFirst().id==0)db.appendBatch("native-me-"+UUID.randomUUID(),rows);
        for(var expected:rows){
            var q=new LogQuery();q.type=expected.type;q.exactId=expected.id;q.untilTs=Long.MAX_VALUE;q.requireDetails=true;q.limit=2;
            var details=db.query(q);check(details.size()==1,"ME transfer missing/duplicated by exact ID");var read=details.getFirst();
            check(expected.beAfter.equals(read.beAfter)&&java.util.Objects.equals(expected.itemStackNbt,read.itemStackNbt)&&expected.extra.equals(read.extra)
                    &&Ae2TransferDetails.context(read)!=null&&Ae2TransferDetails.summary(read).amount()==Ae2TransferDetails.summary(expected).amount()
                    &&java.util.Objects.equals(expected.actorUuid,read.actorUuid)&&java.util.Objects.equals(expected.actorName,read.actorName)
                    &&expected.source.equals(read.source)&&expected.dim.equals(read.dim)&&expected.x==read.x&&expected.y==read.y&&expected.z==read.z,"ME full resource key/long/source/address lost in minimal details");
            q.requireDetails=false;var feed=db.query(q);check(feed.size()==1&&Ae2TransferDetails.summary(feed.getFirst())!=null
                    &&Ae2TransferDetails.summary(feed.getFirst()).equals(Ae2TransferDetails.summary(expected)),"ME feed lost exact type/resource/long amount");
            check(Ae2TransferDetails.summary(feed.getFirst()).amountLabel().contains(Long.toString(Ae2TransferDetails.summary(expected).amount())),"ME feed rendered truncated amount");
        }
        System.out.println("AE2_TRANSFER_CLICKHOUSE_OK: minimal-mode exact full key/components, long amount, typed feed, source/address and ID survive database reopen");
        check(rows.stream().anyMatch(r -> Ae2TransferDetails.context(r).getString("Domain").equals("device-slot")), "physical slot fixture missing");
        System.out.println("AE2_DEVICE_CLICKHOUSE_OK: physical slot components/domain/count, exact ID, source/address and feed survive minimal mode and reopened connection");
        check(rows.stream().anyMatch(r -> r.source.startsWith("ae2:PatternAccessTermMenu:terminal=")), "remote fixture missing");
        System.out.println("AE2_REMOTE_CLICKHOUSE_OK: full pattern/components/delta, actor, provider coordinates, original terminal/source/slot and exact ID/feed survive minimal mode and reopened connection");
    }
    private static void verifyMeConfigurations(ClickHouseLogStorage db,List<LogEntry> rows)throws Exception{
        if(rows.getFirst().id==0)db.appendBatch("native-me-config-"+UUID.randomUUID(),rows);
        for(var expected:rows){
            var q=new LogQuery();q.type=expected.type;q.exactId=expected.id;q.untilTs=Long.MAX_VALUE;q.requireDetails=true;q.limit=2;
            var detail=db.query(q);check(detail.size()==1,"ME configuration missing/duplicated exact ID");var read=detail.getFirst();
            check(expected.beBefore.equals(read.beBefore)&&expected.beAfter.equals(read.beAfter)&&java.util.Objects.equals(expected.itemStackNbt,read.itemStackNbt)
                    &&expected.extra.equals(read.extra)&&Ae2ConfigurationDetails.context(read)!=null&&expected.actorUuid.equals(read.actorUuid)&&expected.actorName.equals(read.actorName)
                    &&expected.dim.equals(read.dim)&&expected.source.equals(read.source)&&expected.x==read.x&&expected.y==read.y&&expected.z==read.z,"ME configuration before/after/components/metadata lost in minimal details");
            q.requireDetails=false;var feed=db.query(q);check(feed.size()==1&&expected.extra.equals(feed.getFirst().extra)&&Ae2ConfigurationDetails.label(feed.getFirst()).equals(Ae2ConfigurationDetails.label(expected)),"ME configuration feed label lost");
        }
        System.out.println("AE2_CONFIGURATION_CLICKHOUSE_OK: minimal mode retains both full filter/upgrade/cell/setting states, components, exact long, actor/address, feed/ID and reopened connection");
    }
    private static void verifyClientReportHistory(ClickHouseLogStorage db, Instant now,
                                                  ClientReportPayloads.Report original) throws java.io.IOException {
        UUID player = UUID.randomUUID();
        String name = "ReportHistory";
        var completeEmpty = new ClientReportPayloads.Report(0, List.of(), List.of(), false);
        var partialEmpty = new ClientReportPayloads.Report(0, List.of(), List.of(), true);
        db.storeClientReport(player, new ClickHouseLogStorage.ClientReport(name, now.minus(Duration.ofDays(9)), original));
        db.storeClientReport(player, new ClickHouseLogStorage.ClientReport(name, now.minus(Duration.ofDays(8)), completeEmpty));
        db.storeClientReport(player, new ClickHouseLogStorage.ClientReport(name, now.minusMillis(100), original));
        db.storeClientReport(player, new ClickHouseLogStorage.ClientReport(name, now.minusMillis(80), partialEmpty));
        var afterPartial = db.findClientReportHistory(null, name, 1, 12);
        check(afterPartial.total() == 2 && afterPartial.changes().stream().noneMatch(change ->
                change.type() == ClientReportHistory.Type.REMOVED), "Partial report implied removals or expired changes were exposed");
        var removal = new ClickHouseLogStorage.ClientReport(name, now.minusMillis(60), completeEmpty);
        db.storeClientReport(player, removal);
        db.storeClientReport(player, removal);
        check(db.findClientReportHistory(player, "OldName", 1, 12).total() == 4, "Report retry duplicated changes");
        db.storeClientReport(player, new ClickHouseLogStorage.ClientReport(name, now.minusMillis(40), original));
        var unchangedWithoutHashes = new ClientReportPayloads.Report(0,
                original.mods().stream().map(mod -> new ClientReportPayloads.Mod(mod.id(), mod.version(), mod.displayName(), "")).toList(),
                original.packs(), false);
        db.storeClientReport(player, new ClickHouseLogStorage.ClientReport(name, now.minusMillis(20), unchangedWithoutHashes));
        db.storeClientReport(player, new ClickHouseLogStorage.ClientReport(name, now, original));
        var updated = db.findClientReportHistory(null, name, 1, 2);
        check(updated.total() == 6 && updated.changes().stream().allMatch(change ->
                change.type() == ClientReportHistory.Type.RETURNED), "A reappearing resource or missing hash was classified incorrectly");
        var removed = db.findClientReportHistory(player, name, 2, 2);
        check(removed.changes().stream().allMatch(change -> change.type() == ClientReportHistory.Type.REMOVED
                && change.before() != null), "Report history lost the removed entries");
        System.out.println("CLIENT_REPORT_WEEKLY_HISTORY_OK");
    }

    private static void verifyClientReportRetention(ClickHouseLogStorage db, String endpoint, String user, String password,
                                                    UUID player, UUID offlinePlayer, UUID legacyPlayer, Instant time,
                                                    ClientReportPayloads.Report report) throws Exception {
        var expected = new ClickHouseLogStorage.ClientReport("NativeAudit", time, report);
        check(expected.equals(db.findClientReport(player, "UnrelatedName")), "Latest client report did not survive reconnect by UUID");
        check(expected.equals(db.findClientReport(null, "nativeaudit")), "Offline report missing by case-insensitive nickname");
        check(db.findClientReport(null, "earlieraudit") == null, "Offline lookup found a superseded report");
        var legacy = db.findClientReport(legacyPlayer, "UnrelatedName");
        check(legacy != null && legacy.report().mods().equals(List.of(new ClientReportPayloads.Mod("legacy_mod", "1"))),
                "Legacy report was not migrated or lost its ID fallback");
        var offline = new ClickHouseLogStorage.ClientReport("OfflineAudit", time.minus(Duration.ofDays(8)), report);
        check(offline.equals(db.findClientReport(offlinePlayer, "UnrelatedName"))
                        && offline.equals(db.findClientReport(null, "offlineaudit")),
                "The last offline report expired");
        executeNativeSql(endpoint, user, password, "OPTIMIZE TABLE " + db.clientReportTable() + " FINAL");
        String count = executeNativeSql(endpoint, user, password, "SELECT count() FROM " + db.clientReportTable()
                + " WHERE player_uuid = toUUID('" + player + "')");
        check(count.strip().equals("1"), "Latest report table retained superseded rows after merge");
        check(expected.equals(db.findClientReport(null, "nativeaudit"))
                        && offline.equals(db.findClientReport(null, "offlineaudit")), "Merge removed a current report");
        System.out.println("CLIENT_REPORT_CLICKHOUSE_OK: legacy migration, offline lookup after eight days, out-of-order replacement and merge");
    }

    private static void seedLegacyClientReport(String endpoint, String user, String password, UUID player, Instant time)
            throws Exception {
        executeNativeSql(endpoint, user, password, "CREATE DATABASE IF NOT EXISTS avilixlogger_ci");
        String table = "avilixlogger_ci.avilixlogger_client_reports";
        executeNativeSql(endpoint, user, password, "CREATE TABLE IF NOT EXISTS " + table
                + " (player_uuid UUID, player_name String, received_ms UInt64, payload String)"
                + " ENGINE = ReplacingMergeTree ORDER BY (player_uuid, received_ms)"
                + " TTL toDateTime(intDiv(received_ms + 999, 1000), 'UTC') + INTERVAL 24 HOUR");
        var row = new com.google.gson.JsonObject();
        row.addProperty("player_uuid", player.toString());
        row.addProperty("player_name", "LegacyAudit");
        row.addProperty("received_ms", time.toEpochMilli());
        row.addProperty("payload", "{\"mods\":[[\"legacy_mod\",\"1\"]],\"packs\":[],\"truncated\":false}");
        executeNativeSql(endpoint, user, password, "INSERT INTO " + table + " FORMAT JSONEachRow\n" + row + "\n");
    }

    private static void seedOldWeaponSchema(String endpoint, String user, String password) throws Exception {
        for (String table : List.of("entities", "items", "players")) {
            executeNativeSql(endpoint, user, password,
                    "ALTER TABLE avilixlogger_ci.avilixlogger_" + table + " DROP COLUMN IF EXISTS be_after");
        }
    }

    private static String executeNativeSql(String endpoint, String user, String password, String sql) throws Exception {
        var url = java.net.URI.create(endpoint).toURL();
        if (!java.util.Set.of("127.0.0.1", "localhost", "[::1]").contains(url.getHost())) {
            throw new IllegalArgumentException("Native SQL fixture requires isolated loopback ClickHouse");
        }
        var connection = (java.net.HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(10000);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Authorization", "Basic " + java.util.Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        try {
            try (var output = connection.getOutputStream()) {
                output.write(sql.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            if (status != 200) {
                try (var error = connection.getErrorStream()) {
                    throw new AssertionError("Native ClickHouse SQL failed with HTTP " + status + ": "
                            + (error == null ? "" : new String(error.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)));
                }
            }
            try (var input = connection.getInputStream()) {
                return new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static void verifyWeapons(ClickHouseLogStorage db,List<LogEntry> weapons){
        for(var weapon:weapons){
            var q=new LogQuery();q.requireDetails=true;q.sourcePrefix="mod:scguns:";q.exactId=weapon.id;q.untilTs=Long.MAX_VALUE;q.limit=1;
            var rows=db.query(q);check(rows.size()==1 && rows.getFirst().id==weapon.id && weapon.beAfter.equals(rows.getFirst().beAfter),"native weapon evidence lost for "+weapon.type);
            var pose=WeaponCombatTrace.pose(rows.getFirst(),"source");check(pose!=null && pose.x()==-2.125 && pose.yaw()==29.25f && pose.pitch()==-23.5f,"native precision/orientation lost");
            if(weapon.actorUuid==null){
                var shot=WeaponCombatTrace.Shot.read(WeaponCombatTrace.context(rows.getFirst()).getCompound("Shot"));
                check(rows.getFirst().actorUuid==null&&shot!=null&&shot.fromMechanism()&&shot.actor()==null&&shot.mechanism().getString("OwnerName").equals("NativeTurretOwner"),"native turret owner/actor semantics changed");
            }
        }
    }

    private static void verifyTextEdit(ClickHouseLogStorage db,LogEntry text)throws Exception{
        if(text.id==0)db.appendBatch("native-supplementaries-text-"+UUID.randomUUID(),List.of(text));
        var q=new LogQuery();q.type=text.type;q.requireDetails=true;q.exactId=text.id;q.untilTs=Long.MAX_VALUE;q.limit=1;var rows=db.query(q);
        check(rows.size()==1,"native text holder edit missing by exact ID");var row=rows.getFirst();check(text.actorUuid.equals(row.actorUuid)&&text.actorName.equals(row.actorName)&&row.x==-37&&row.y==103&&row.z==61&&text.beBefore.equals(row.beBefore)&&text.beAfter.equals(row.beAfter),"native text holder edit lost author, position or full before/after");
        q.requireDetails=false;check(db.query(q).stream().anyMatch(e->e.id==text.id),"native text holder edit missing from feed");
        System.out.println("SUPPLEMENTARIES_TEXT_CLICKHOUSE_OK: exact author, block position, both full holder states and ID/feed survive minimal mode and reopened connection");
    }
    private static void verifyDisplay(ClickHouseLogStorage db,LogEntry display)throws Exception{
        if(display.id==0)db.appendBatch("native-supplementaries-display-"+UUID.randomUUID(),List.of(display));
        var q=new LogQuery();q.type=display.type;q.requireDetails=true;q.exactId=display.id;q.untilTs=Long.MAX_VALUE;q.limit=1;var rows=db.query(q);
        check(rows.size()==1,"native display missing by exact ID");var row=rows.getFirst();
        check(row.actorUuid==null&&display.actorName.equals(row.actorName)&&row.x==64&&row.y==104&&row.z==45&&display.source.equals(row.source)&&display.extra.equals(row.extra)&&display.beBefore.equals(row.beBefore)&&display.beAfter.equals(row.beAfter),"native display lost system actor, target/mechanism, completion or book data");
        q.requireDetails=false;check(db.query(q).stream().anyMatch(e->e.id==display.id),"native display missing from feed");
        System.out.println("SUPPLEMENTARIES_DISPLAY_CLICKHOUSE_OK: system actor, exact target/mechanism, failed completion flag and complete raw/filtered book components survive minimal mode, ID/feed and reopen");
    }
    private static void verifyConversion(ClickHouseLogStorage db,LogEntry conversion)throws Exception{
        if(conversion.id==0)db.appendBatch("native-conversion-"+UUID.randomUUID(),List.of(conversion));
        var q=new LogQuery();q.type=ActionType.ITEM_TRANSFORM;q.requireDetails=true;q.exactId=conversion.id;q.untilTs=Long.MAX_VALUE;q.limit=1;var rows=db.query(q);
        check(rows.size()==1&&conversion.playerInvBefore.equals(rows.getFirst().playerInvBefore)&&conversion.playerInvAfter.equals(rows.getFirst().playerInvAfter),"native conversion inventory receipt lost before/after");
        q.requireDetails=false;check(db.query(q).stream().anyMatch(e->e.id==conversion.id),"native conversion missing from feed");
        System.out.println("ITEM_CONVERSION_CLICKHOUSE_OK: exact inventory values and ID/feed survive minimal mode and reopened connection");
    }
    private static void verifyReceipts(ClickHouseLogStorage db,List<LogEntry> receipts)throws Exception{
        if(receipts.getFirst().id==0)db.appendBatch("native-item-receipts-"+UUID.randomUUID(),receipts);
        for(var receipt:receipts){var q=new LogQuery();q.type=receipt.type;q.requireDetails=true;q.exactId=receipt.id;q.untilTs=Long.MAX_VALUE;q.limit=1;var rows=db.query(q);check(rows.size()==1,"native receipt missing by exact ID");var row=rows.getFirst();
            check(java.util.Objects.equals(row.actorUuid,receipt.actorUuid)&&row.count==receipt.count&&row.beAfter.equals(receipt.beAfter)&&row.itemStackNbt.equals(receipt.itemStackNbt)&&row.x==receipt.x&&row.z==receipt.z&&!ItemTransactionAudit.describe(row).isEmpty(),"native receipt lost actor/recipient, costs/delivery, position or details");q.requireDetails=false;check(db.query(q).stream().anyMatch(e->e.id==receipt.id),"native receipt missing in item feed");}
        System.out.println("ITEM_RECEIPT_CLICKHOUSE_OK: gift/trade metadata, quantities, exact target, actor, costs, feed and details survive minimal mode and reopened connection");
    }
    private static void verifyInteraction(ClickHouseLogStorage db,LogEntry interaction){
        var q=new LogQuery();q.requireDetails=true;q.exactId=interaction.id;q.limit=1;q.untilTs=Long.MAX_VALUE;
        var rows=db.query(q);check(rows.size()==1,"native restorable interaction missing by exact ID");var row=rows.getFirst();
        check(interaction.actorUuid.equals(row.actorUuid)&&row.x==-37&&row.y==103&&row.z==61&&interaction.blockBefore.equals(row.blockBefore)&&interaction.blockAfter.equals(row.blockAfter),"native interaction lost actor, position or state values");
        check(BlockChangeDetails.changes(row).stream().anyMatch(s->s.contains("open")),"native interaction property unavailable in details");
        q.requireDetails=false;check(db.query(q).stream().anyMatch(e->e.id==interaction.id),"native interaction absent from feed");
        System.out.println("BLOCK_INTERACTION_CLICKHOUSE_OK: minimal mode preserves restorable states, actor, coordinates, exact ID/feed and property details");
    }
    private static void verifySetting(ClickHouseLogStorage db,LogEntry setting){
        var q=new LogQuery();q.requireDetails=true;q.exactId=setting.id;q.limit=1;q.untilTs=Long.MAX_VALUE;
        var rows=db.query(q);check(rows.size()==1&&setting.actorUuid.equals(rows.getFirst().actorUuid)&&setting.beBefore.equals(rows.getFirst().beBefore)&&setting.beAfter.equals(rows.getFirst().beAfter),"native setting before/after or actor lost with optional details disabled");
        System.out.println("GUI_SETTING_CLICKHOUSE_OK: global gift setting and actor survive optional detail pruning and exact ID lookup");
    }

    private static void verifyDetails(List<LogEntry> rows, LogEntry block, LogEntry item) {
        var restored = rows.stream().filter(e -> e.id == block.id).findFirst().orElseThrow(
                () -> new AssertionError("Native ClickHouse did not return block ID after flush"));
        check(block.blockBefore.equals(restored.blockBefore) && block.blockAfter.equals(restored.blockAfter)
                        && block.beBefore.equals(restored.beBefore) && block.beAfter.equals(restored.beAfter),
                "Native ClickHouse dropped block/BE rollback payload");
        var inventory = rows.stream().filter(e -> e.id == item.id).findFirst().orElseThrow(
                () -> new AssertionError("Native ClickHouse did not return inventory event after flush"));
        check(item.itemStackNbt.equals(inventory.itemStackNbt) && item.count == inventory.count,
                "Native ClickHouse dropped item count/components");
    }
}
