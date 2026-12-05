package com.roften.avilixlogger.core;

import com.roften.avilixlogger.LoggerConfig;
import com.roften.avilixlogger.compat.airplanes.AirplanesCompatHooks;
import com.roften.avilixlogger.compat.aeronautics.AeronauticsCompatHooks;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.item.ItemStack;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.Level;
import net.minecraft.world.Container;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.ProjectileImpactEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.living.LivingEntityUseItemEvent;
import net.neoforged.neoforge.event.entity.item.ItemTossEvent;
import net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent;
import net.neoforged.neoforge.event.entity.player.PlayerContainerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.EntityMountEvent;
import net.neoforged.neoforge.event.level.BlockEvent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.lang.reflect.Method;

/**
 * Core capture layer. Designed to be server-side and mod-agnostic.
 */
public final class LoggerEventHandlers {

    /**
     * Dedup for noisy pickup events (some stacks/mods fire ItemEntityPickupEvent.Pre multiple times
     * per single logical pickup).
     * Key format: playerUUID:itemEntityUUID
     */
    private static final Map<String, Long> RECENT_PICKUPS = new ConcurrentHashMap<>();

    /**
     * Dedup for drop/toss logging.
     * Key format: playerUUID:itemEntityUUID
     */
    private static final Map<String, Long> RECENT_DROPS = new ConcurrentHashMap<>();

    /**
     * Anti-spam bucket for deliberately broad audit events: item use, block use, entity attacks.
     * These events are useful for investigations, but some mods fire them very often.
     */
    private static final Map<String, Long> RECENT_GENERIC_ACTIONS = new ConcurrentHashMap<>();

    private static boolean shouldLogRecent(Map<String, Long> map, String key, long nowMs, long windowMs) {
        if (key == null) return true;
        Long prev = map.get(key);
        if (prev != null && (nowMs - prev) >= 0 && (nowMs - prev) < windowMs) {
            return false;
        }
        map.put(key, nowMs);

        return true;
    }

    public static void cleanupBackground(long now) {
        long cutoff = now - 10_000;
        for (var map : java.util.List.of(RECENT_PICKUPS, RECENT_DROPS, RECENT_GENERIC_ACTIONS))
            map.entrySet().removeIf(entry -> entry.getValue() < cutoff);
        PRE_DEATH.entrySet().removeIf(entry -> now - entry.getValue().ts > 30_000);
        PENDING_BLOCK_CONTAINER_OPEN.entrySet().removeIf(entry -> now - entry.getValue().ts > 10_000);
        PENDING_ENTITY_CONTAINER_OPEN.entrySet().removeIf(entry -> now - entry.getValue().ts > 10_000);
        ActorTracker.cleanup(60_000);
        CreateContraptionSnapshotStore.cleanup();
        CreateOwnershipTracker.cleanupBackground(now);
        AeronauticsCompatHooks.cleanupBackground(now);
    }

    public static void shutdownBackground() {
        OPEN_CONTAINER.clear(); OPEN_ENTITY_CONTAINER.clear(); OPEN_GENERIC_MENU.clear();
        PENDING_BLOCK_CONTAINER_OPEN.clear(); PENDING_ENTITY_CONTAINER_OPEN.clear();
        PRE_DEATH.clear();
        RECENT_PICKUPS.clear(); RECENT_DROPS.clear(); RECENT_GENERIC_ACTIONS.clear();
        RecentPlayerActionTracker.clear();
        CreateContraptionSnapshotStore.clear();
    }

    private static void runAfterTicks(ServerLevel level, int delayTicks, Runnable task) {
        if (level != null && task != null) ServerTickScheduler.schedule(level.getServer(), delayTicks, task);
    }

    private static final class ContainerCtx {
        long captureGeneration=ServerCaptureGuard.generation();
        final String dim;
        final BlockPos pos;
        final int containerId;
        CompoundTag beforeSlots;
        CompoundTag beforeBe;

        ContainerCtx(String dim, BlockPos pos, int containerId, CompoundTag beforeSlots, CompoundTag beforeBe) {
            this.dim = dim;
            this.pos = pos;
            this.containerId = containerId;
            this.beforeSlots = beforeSlots;
            this.beforeBe = beforeBe;
        }
    }

    // player uuid -> last opened container context (best-effort)
    private static final Map<UUID, ContainerCtx> OPEN_CONTAINER = new ConcurrentHashMap<>();

    private static final class PendingBlockContainerOpen {
        final long captureGeneration=ServerCaptureGuard.generation();
        final long ts;
        final String dim;
        final BlockPos pos;
        final BlockState blockAfter;
        CompoundTag beforeBe;
        final boolean openLogged;

        PendingBlockContainerOpen(long ts, String dim, BlockPos pos, BlockState blockAfter, CompoundTag beforeBe, boolean openLogged) {
            this.ts = ts;
            this.dim = dim;
            this.pos = pos;
            this.blockAfter = blockAfter;
            this.beforeBe = beforeBe;
            this.openLogged = openLogged;
        }
    }

    // player uuid -> staged block container open (confirmed later by PlayerContainerEvent.Open)
    private static final Map<UUID, PendingBlockContainerOpen> PENDING_BLOCK_CONTAINER_OPEN = new ConcurrentHashMap<>();

    private static final class EntityContainerCtx {
        long captureGeneration=ServerCaptureGuard.generation();
        final String dim;
        final UUID entityUuid;
        final String entityType;
        final String entityName;
        CompoundTag beforeInv;

        EntityContainerCtx(String dim, UUID entityUuid, String entityType, String entityName, CompoundTag beforeInv) {
            this.dim = dim;
            this.entityUuid = entityUuid;
            this.entityType = entityType;
            this.entityName = entityName;
            this.beforeInv = beforeInv;
        }
    }

    // player uuid -> last opened ENTITY container context (best-effort)
    private static final Map<UUID, EntityContainerCtx> OPEN_ENTITY_CONTAINER = new ConcurrentHashMap<>();

    private static final class GenericMenuCtx {
        long captureGeneration=ServerCaptureGuard.generation();
        final String dim;
        final int containerId;
        final String menuClass;
        CompoundTag beforeSlots;

        GenericMenuCtx(String dim, int containerId, String menuClass, CompoundTag beforeSlots) {
            this.dim = dim;
            this.containerId = containerId;
            this.menuClass = menuClass;
            this.beforeSlots = beforeSlots;
        }
    }

    private static final Map<UUID, GenericMenuCtx> OPEN_GENERIC_MENU = new ConcurrentHashMap<>();

    private static final class PendingEntityContainerOpen {
        final long captureGeneration=ServerCaptureGuard.generation();
        final long ts;
        final String dim;
        final UUID entityUuid;
        final String entityType;
        CompoundTag beforeInv;

        PendingEntityContainerOpen(long ts, String dim, UUID entityUuid, String entityType, CompoundTag beforeInv) {
            this.ts = ts;
            this.dim = dim;
            this.entityUuid = entityUuid;
            this.entityType = entityType;
            this.beforeInv = beforeInv;
        }
    }

    // player uuid -> staged entity container open (confirmed later by PlayerContainerEvent.Open)
    private static final Map<UUID, PendingEntityContainerOpen> PENDING_ENTITY_CONTAINER_OPEN = new ConcurrentHashMap<>();

    private static final class PreDeathSnapshot {
        final long ts;
        final String dim;
        final int x, y, z;
        final String entityType;
        final java.util.UUID entityUuid;
        final CompoundTag entityNbt; // snapshot while entity is still alive

        PreDeathSnapshot(long ts, String dim, int x, int y, int z, String entityType, java.util.UUID entityUuid, CompoundTag entityNbt) {
            this.ts = ts;
            this.dim = dim;
            this.x = x;
            this.y = y;
            this.z = z;
            this.entityType = entityType;
            this.entityUuid = entityUuid;
            this.entityNbt = entityNbt;
        }
    }

    // entity uuid -> snapshot captured right before lethal damage
    private static final Map<java.util.UUID, PreDeathSnapshot> PRE_DEATH = new ConcurrentHashMap<>();


    @SubscribeEvent
    public void onBlockBreak(BlockEvent.BreakEvent event) {
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(1)) return;
        if (CreateActorContext.isTechnicalPlayer(event.getPlayer())) return;
        if (!LoggerConfig.isCaptureEnabled() || !LoggerConfig.VALUES.logBlocks.get()) return;
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        Player p = event.getPlayer();
        if (p == null) return;

        // In inspect mode, prevent actual breaking (important for Creative where client can destroy instantly).
        if (InspectManager.isInspecting(p) && InspectManager.isHoldingTool(p)) {
            event.setCanceled(true);
            if (p instanceof ServerPlayer sp) {
                inspectAndSend(level, sp, event.getPos(), level.getBlockState(event.getPos()));
            }
            return;
        }

        ItemStack used0 = ItemStack.EMPTY;
        try { if (p instanceof ServerPlayer sp0) used0 = sp0.getMainHandItem(); } catch (Throwable ignored) {}
        try (var scope = CauseContext.push(p, CauseContext.Kind.BREAK_BLOCK, event.getPos(), used0)) {

        BlockPos pos = event.getPos().immutable();
        // The actual mutation is recorded by ServerLevelSetBlockMixin after it succeeds. Keeping
        // an event-side row here used to store the old state as both before and after.
        try {
            if (p instanceof ServerPlayer sp2) RecentPlayerActionTracker.note(level, sp2, pos, RecentPlayerActionTracker.ActionKind.BREAK_BLOCK, sp2.getMainHandItem());
        } catch (Throwable ignored) {}

        }
    }

    @SubscribeEvent
    public void onBlockPlace(BlockEvent.EntityPlaceEvent event) {
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(1)) return;
        if (CreateActorContext.isTechnicalPlayer(event.getEntity() instanceof Player p0 ? p0 : null)) return;
        if (!LoggerConfig.isCaptureEnabled() || !LoggerConfig.VALUES.logBlocks.get()) return;
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        Entity entity = event.getEntity();
        if (!(entity instanceof Player p)) return;

        // In inspect mode, block placement should not occur.
        if (InspectManager.isInspecting(p) && InspectManager.isHoldingTool(p)) {
            event.setCanceled(true);
            return;
        }

        ItemStack used0 = ItemStack.EMPTY;
        try { if (p instanceof ServerPlayer sp0) used0 = sp0.getMainHandItem(); } catch (Throwable ignored) {}
        try (var scope = CauseContext.push(p, CauseContext.Kind.PLACE_BLOCK, event.getPos(), used0)) {

        BlockPos pos = event.getPos().immutable();
        if ("create:cart_assembler".equals(String.valueOf(BuiltInRegistries.BLOCK.getKey(event.getPlacedBlock().getBlock()))) && !event.isCanceled()) {
            var be = level.getBlockEntity(pos);
            if (be != null) { CompoundTag owner = new CompoundTag(); owner.putUUID("Owner", p.getUUID()); owner.putString("Name", p.getName().getString()); be.getPersistentData().put("AvilixCartPlacer", owner); be.setChanged(); }
        }
        // The universal setBlock hook owns the successful before/after snapshot.
        try {
            if (p instanceof ServerPlayer sp2) RecentPlayerActionTracker.note(level, sp2, pos, RecentPlayerActionTracker.ActionKind.PLACE_BLOCK, sp2.getMainHandItem());
        } catch (Throwable ignored) {}

        }
    }

    @SubscribeEvent
    public void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        if (CaptureTypePolicy.suppressed()) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        Player p = event.getEntity();
        if (p == null) return;

        if (InspectManager.isInspecting(p) && InspectManager.isHoldingTool(p)) {
            BlockPos pos = event.getPos().immutable();
            BlockState state = level.getBlockState(pos);
            if (p instanceof ServerPlayer sp) {
                inspectAndSend(level, sp, pos, state);
            }
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onRightClickItem(PlayerInteractEvent.RightClickItem event) {
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(4)) return;
        if (CreateActorContext.isTechnicalPlayer(event.getEntity())) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel level)) return;

        ItemStack used0 = event.getItemStack() != null ? event.getItemStack() : ItemStack.EMPTY;
        try (var scope = CauseContext.push(sp, CauseContext.Kind.USE_ITEM, sp.blockPosition(), used0)) {
            // Some items spawn entities without going through RightClickBlock.
            try { RecentPlayerActionTracker.note(level, sp, sp.blockPosition(), RecentPlayerActionTracker.ActionKind.RIGHT_CLICK_ITEM, used0); } catch (Throwable ignored) {}
            if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONRIGHTCLICKITEM.enabled()) return;
            logItemUseIfNeeded(level, sp, used0, sp.blockPosition(), "right_click_item");
        }
    }

    @SubscribeEvent
    public void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (CaptureTypePolicy.suppressed()) return;
        if (CreateActorContext.isTechnicalPlayer(event.getEntity())) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        Player p = event.getEntity();
        if (p == null) return;

        ItemStack used0 = event.getItemStack() != null ? event.getItemStack() : ItemStack.EMPTY;
        try (var scope = CauseContext.push(p, CauseContext.Kind.USE_BLOCK, event.getPos(), used0)) {

        // Remember recent interaction for best-effort attribution of entity spawns
        // that do not preserve the placer/actor (e.g. modded frames/decorations).
        try {
            if (p instanceof ServerPlayer sp) {
                BlockPos base = event.getPos();
                RecentPlayerActionTracker.note(level, sp, base, RecentPlayerActionTracker.ActionKind.RIGHT_CLICK_BLOCK, used0);
                try {
                    var face = event.getFace();
                        if (face != null) RecentPlayerActionTracker.note(level, sp, base.relative(face), RecentPlayerActionTracker.ActionKind.RIGHT_CLICK_BLOCK, used0);
                } catch (Throwable ignored) {}
                try { AeronauticsCompatHooks.notePlayerBlockAction(level, sp, base, used0, "right_click_block"); } catch (Throwable ignored2) {}
            }
        } catch (Throwable ignored) {}

        // Track Create device interactions for later attribution (Schematicannon/contraptions).
        try { CreateOwnershipTracker.onRightClickBlock(event); } catch (Throwable ignored) {}

        BlockPos pos = event.getPos().immutable();
        BlockState state = level.getBlockState(pos);

        // Inspect tool mode (CoreProtect-like): when enabled, right-click with the configured tool prints history
        // and does NOT trigger the normal interaction.
        if (InspectManager.isInspecting(p) && InspectManager.isHoldingTool(p)) {
            if (p instanceof ServerPlayer sp) {
                inspectAndSend(level, sp, pos, state);
            }
            event.setCanceled(true);
            return;
        }

        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONRIGHTCLICKBLOCK.enabled()) return;
        logBlockUseIfNeeded(level, p, pos, state, used0, event.getFace());

        BlockEntity interactionBe = null;
        try { if (state.hasBlockEntity()) interactionBe = level.getBlockEntity(pos); } catch (Throwable ignored) {}
        String stagedDim = null;
        BlockState stagedBlockState = null;
        CompoundTag stagedBeforeBe = null;
        boolean stagedSnapshot = false;

        // 1) Stage a possible menu/container open for any block interaction.
        // Some modded storages / "кладовщики" open a menu but do not expose a vanilla Container/MenuProvider
        // on the block itself, so relying only on isInventoryLike() misses them completely.
        if (LoggerConfig.VALUES.logContainers.get()) {
            String dim = level.dimension().location().toString();
            boolean inventoryLike = false;
            try { inventoryLike = isInventoryLike(level, pos, state, interactionBe); } catch (Throwable ignored) {}
            BlockState blockAfter = state;
            CompoundTag beforeBe = null;
            try { beforeBe = NbtSerde.snapshotBlockEntity(level, interactionBe); } catch (Throwable ignored) {}
            stagedDim = dim;
            stagedBlockState = blockAfter;
            stagedBeforeBe = beforeBe;
            stagedSnapshot = true;
            PENDING_BLOCK_CONTAINER_OPEN.put(p.getUUID(), new PendingBlockContainerOpen(
                    System.currentTimeMillis(),
                    dim,
                    pos.immutable(),
                    blockAfter,
                    beforeBe,
                    inventoryLike && LoggerConfig.VALUES.logBlocks.get()
            ));

            if (inventoryLike && LoggerConfig.VALUES.logBlocks.get()) {
                LogEntry e = new LogEntry();
                e.ts = System.currentTimeMillis();
                e.dim = dim;
                e.type = ActionType.CONTAINER_OPEN;
                e.actorUuid = CauseContext.actorUuid(p);
                e.actorName = CauseContext.actorName(p);
                e.x = pos.getX();
                e.y = pos.getY();
                e.z = pos.getZ();
                e.deferBlockAfter(blockAfter);
                e.extra = "open " + BuiltInRegistries.BLOCK.getKey(state.getBlock());
                LoggerRuntime.storage(level).append(e);
            }
        }

        // 2) Generic interaction logging (fillable blocks, depot-like blocks, modded mechanics).
        //    We snapshot the blockstate and, if present, block-entity NBT BEFORE interaction and compare next tick.
        if (!LoggerConfig.VALUES.logBlocks.get()) return;
        if (!shouldTrackDelayedInteraction(state, interactionBe)) return;
        final String dim = stagedDim != null ? stagedDim : level.dimension().location().toString();
        final BlockState beforeState = stagedSnapshot ? stagedBlockState : state;
        final BlockEntity be0 = stagedSnapshot ? null : interactionBe;
        final CompoundTag beforeTag = stagedSnapshot ? stagedBeforeBe : (be0 != null ? NbtSerde.snapshotBlockEntity(level, be0) : null);
        final CompoundTag usedTag = NbtSerde.snapshotItemStack(used0, level.registryAccess());
        // The before/used snapshots are shared by every delayed check and never mutate.
        final long sharedPayloadBytes = PayloadSizeEstimator.estimateTags(beforeTag, usedTag);
        final UUID actorUuid = null;
        final String actorName = "SYSTEM[unconfirmed delayed change]";

        final java.util.concurrent.atomic.AtomicBoolean logged = new java.util.concurrent.atomic.AtomicBoolean(false);

        // Some blocks mutate state/BE not immediately (modded mechanics). Check a short window of ticks.
        for (int t = 1, maxScanTicks = Math.max(1, LoggerConfig.VALUES.interactionScanTicks.get()); t <= maxScanTicks; t++) {
            int delay = t;
            runAfterTicks(level, delay, () -> {
                if (logged.get()) return;
                try {
                BlockState afterState0 = level.getBlockState(pos);
                BlockEntity be1 = afterState0.hasBlockEntity() ? level.getBlockEntity(pos) : null;
                CompoundTag afterTag = be1 != null ? NbtSerde.snapshotBlockEntity(level, be1) : null;
                if (beforeState == afterState0 && beforeTag == null && afterTag == null) return;
                final String afterBlockId = BuiltInRegistries.BLOCK.getKey(afterState0.getBlock()).toString();
                final var registryAccess = level.registryAccess();
                final LogStorage storage = LoggerRuntime.storage(level);
                final long eventTs = System.currentTimeMillis();
                AsyncLogProcessor.submit(sharedPayloadBytes + (afterTag == null ? 0L : 2L * afterTag.sizeInBytes()), () -> {
                    if (logged.get()) return;
                    boolean stateChanged = beforeState != afterState0;
                    boolean beChanged = !java.util.Objects.equals(beforeTag, afterTag);
                    if (!stateChanged && !beChanged) return;
                    if (!logged.compareAndSet(false, true)) return;
                    String beforeBe = beChanged ? NbtSerde.toSnbt(beforeTag) : null;
                    String afterBe = beChanged ? NbtSerde.toSnbt(afterTag) : null;
                    String usedItemSnbt = NbtSerde.toSnbt(usedTag);
                    String afterState = NbtSerde.writeBlockState(afterState0);

                    // Human-friendly block interaction entry (covers cauldrons/composters/etc.)
                    if (stateChanged) {
                        LogEntry ie = new LogEntry();
                        ie.ts = eventTs;
                        ie.dim = dim;
                        ie.type = ActionType.BLOCK_INTERACT;
                        ie.actorUuid = actorUuid;
                        ie.actorName = actorName;
                        ie.x = pos.getX();
                        ie.y = pos.getY();
                        ie.z = pos.getZ();
                        ie.deferBlockBefore(beforeState);
                        ie.blockAfter = afterState;
                        if (beChanged && LoggerConfig.VALUES.storeVerboseBeSnapshotsInInteractLogs.get()) {
                            ie.beBefore = beforeBe;
                            ie.beAfter = afterBe;
                        }
                        ie.itemStackNbt = usedItemSnbt;
                        ie.extra = "interact " + afterBlockId;
                        storage.append(ie);
                    }

                    // Block-entity inventory / data changes without a GUI (Create Depot, modded blocks, etc.).
                    // Snapshot capture stays on the server thread, but expensive NBT parsing/diff fan-out is off-thread.
                    if (beChanged) {
                        final String capturedAfterBe = afterBe;
                        final String capturedBlockAfter = NbtSerde.writeBlockState(afterState0);
                        final String capturedExtra = "container change " + afterBlockId;

                        // Keep snapshot entry for deterministic rollback immediately; this preserves full functionality.
                        LogEntry se = new LogEntry();
                        se.ts = eventTs;
                        se.dim = dim;
                        se.type = ActionType.BLOCK_ENTITY_NBT_CHANGE;
                        se.actorUuid = actorUuid;
                        se.actorName = actorName;
                        se.x = pos.getX();
                        se.y = pos.getY();
                        se.z = pos.getZ();
                        se.blockAfter = capturedBlockAfter;
                        se.beBefore = beforeBe;
                        se.beAfter = capturedAfterBe;
                        se.extra = capturedExtra;
                        storage.append(se);

                        if (LoggerConfig.VALUES.logContainers.get()) {
                            var diffs = InventoryDiffUtil.diff(beforeTag, afterTag, registryAccess);
                            if (diffs == null || diffs.isEmpty()) return;
                            long ts = eventTs;
                            for (var d : diffs) {
                                LogEntry de = new LogEntry();
                                de.ts = ts;
                                de.dim = dim;
                                de.type = (d.deltaCount() > 0) ? ActionType.CONTAINER_PUT : ActionType.CONTAINER_TAKE;
                                de.actorUuid = actorUuid;
                                de.actorName = actorName;
                                de.x = pos.getX();
                                de.y = pos.getY();
                                de.z = pos.getZ();
                                de.blockAfter = capturedBlockAfter;
                                if (LoggerConfig.VALUES.storeVerboseBeSnapshotsInDeltaLogs.get()) {
                                    de.beBefore = beforeBe;
                                    de.beAfter = capturedAfterBe;
                                }
                                de.count = Math.abs(d.deltaCount());
                                try {
                                    ItemStack st = d.representative().copy();
                                    st.setCount(Math.max(1, Math.abs(d.deltaCount())));
                                    de.deferSnapshot(LogEntry.SnapshotField.ITEM, NbtSerde.snapshotItemStack(st, registryAccess));
                                } catch (Throwable ignored) {}
                                storage.append(de);
                            }
                        }
                    }
                });
                } catch (Throwable ignored) {
                }
            });
        }
        }
    }


    @SubscribeEvent
    public void onAttackEntity(AttackEntityEvent event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONATTACKENTITY.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(3)) return;
        if (CreateActorContext.isTechnicalPlayer(event.getEntity())) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel level)) return;
        Entity target = event.getTarget();
        if (target == null) return;
        try (var scope = CauseContext.push(sp, CauseContext.Kind.ATTACK_ENTITY, target.blockPosition(), sp.getMainHandItem())) {
            if (!(target instanceof Player)) {
                ActorTracker.note(target.getUUID(), sp.getUUID(), sp.getName().getString());
            }
            try { RecentPlayerActionTracker.note(level, sp, target.blockPosition(), RecentPlayerActionTracker.ActionKind.ATTACK_ENTITY, sp.getMainHandItem()); } catch (Throwable ignored) {}

            if (isEnabled(LoggerConfig.VALUES.logEntityAttacks) && shouldLogGeneric(sp, "ENTITY_ATTACK:" + target.getUUID(), genericCooldownMs())) {
                LogEntry e = new LogEntry();
                e.ts = System.currentTimeMillis();
                e.dim = level.dimension().location().toString();
                e.type = ActionType.ENTITY_ATTACK;
                e.actorUuid = CauseContext.actorUuid(sp);
                e.actorName = CauseContext.actorName(sp);
                e.x = target.blockPosition().getX();
                e.y = target.blockPosition().getY();
                e.z = target.blockPosition().getZ();
                EntityLogIdentity.capture(e, target);
                try { e.deferSnapshot(LogEntry.SnapshotField.ITEM, NbtSerde.snapshotItemStack(sp.getMainHandItem(), level.registryAccess())); } catch (Throwable ignored) {}
                e.extra = "attack entity " + e.entityType;
                LoggerRuntime.storage(level).append(e);
            }
        }
    }

    @SubscribeEvent
    public void onRightClickEntity(PlayerInteractEvent.EntityInteract event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONRIGHTCLICKENTITY.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        // Container interaction can remain enabled while entity interaction is muted.
        if (!CaptureTypePolicy.enabled(3) && !CaptureTypePolicy.enabled(2)) return;
        if (CreateActorContext.isTechnicalPlayer(event.getEntity())) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel level)) return;
        Entity target = event.getTarget();
        if (target == null) return;
        if (target instanceof Player) return;

        try (var scope = CauseContext.push(sp, CauseContext.Kind.INTERACT_ENTITY, target.blockPosition(), sp.getMainHandItem())) {

            // Remember actor for later removal attribution.
            ActorTracker.note(target.getUUID(), sp.getUUID(), sp.getName().getString());

            // Also remember the interaction location to attribute follow-up spawns.
            try { RecentPlayerActionTracker.note(level, sp, target.blockPosition(), RecentPlayerActionTracker.ActionKind.INTERACT_ENTITY, sp.getMainHandItem()); } catch (Throwable ignored) {}

            // Generic entity interaction log (villagers / NPCs / кладовщики / etc.).
            if (LoggerConfig.VALUES.logEntities.get()) {
                LogEntry e = new LogEntry();
                e.ts = System.currentTimeMillis();
                e.dim = level.dimension().location().toString();
                e.type = ActionType.ENTITY_INTERACT;
                e.actorUuid = CauseContext.actorUuid(sp);
                e.actorName = CauseContext.actorName(sp);
                e.x = target.blockPosition().getX();
                e.y = target.blockPosition().getY();
                e.z = target.blockPosition().getZ();
                EntityLogIdentity.capture(e, target);
                if (LoggerConfig.VALUES.storeVerboseEntitySnapshotsInInteractLogs.get()) {
                    try { e.deferSnapshot(LogEntry.SnapshotField.ENTITY, NbtSerde.snapshotEntity(level, target)); } catch (Throwable ignored) {}
                }
                e.extra = "interact entity " + e.entityType;
                LoggerRuntime.storage(level).append(e);
            }

        // Entity container (planes, modded vehicles, etc.)
        // For Immersive Aircraft / Man of Many Planes inventory opens only via:
        //  - Shift + RMB when outside
        //  - Press E when riding (inside)
        // So we DON'T log on every RMB. We stage a pending open when player is sneaking;
        // the actual open is confirmed by PlayerContainerEvent.Open.
            if (!LoggerConfig.VALUES.logContainers.get()) return;
            if (!(target instanceof Container cont)) return;
            if (!sp.isShiftKeyDown()) return;

            String dim = level.dimension().location().toString();
            CompoundTag beforeInv = EntityContainerSerde.snapshot(cont, level.registryAccess());
            if (beforeInv == null) return;

            String entityType = EntityType.getKey(target.getType()).toString();
            PENDING_ENTITY_CONTAINER_OPEN.put(sp.getUUID(), new PendingEntityContainerOpen(System.currentTimeMillis(), dim, target.getUUID(), entityType, beforeInv));
        }
    }

    @SubscribeEvent
    public void onContainerOpen(PlayerContainerEvent.Open event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONCONTAINEROPEN.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(2)) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel level)) return;

        boolean wantContainers = isEnabled(LoggerConfig.VALUES.logContainers);
        boolean wantGui = isEnabled(LoggerConfig.VALUES.logGuiOpen);
        if (!wantContainers && !wantGui) return;

        String dim = level.dimension().location().toString();
        boolean trackedMenu = false;
        if (wantContainers && (com.roften.avilixlogger.compat.corpse.CorpseAudit.opened(sp, event.getContainer())
                || com.roften.avilixlogger.compat.accessories.AccessoriesAudit.opened(sp, event.getContainer())
                || com.roften.avilixlogger.compat.vibrantvaults.VibrantVaultAudit.opened(sp, event.getContainer())
                || com.roften.avilixlogger.compat.industry.DieselAudit.opened(sp, event.getContainer()))) {
            PENDING_BLOCK_CONTAINER_OPEN.remove(sp.getUUID()); PENDING_ENTITY_CONTAINER_OPEN.remove(sp.getUUID());
            return;
        }

        // 0) Block container open confirmed by menu open.
        try {
            if (wantContainers) {
            PendingBlockContainerOpen pending = PENDING_BLOCK_CONTAINER_OPEN.remove(sp.getUUID());
            if (pending != null && pending.captureGeneration==ServerCaptureGuard.generation() && pending.dim.equals(dim) && (System.currentTimeMillis() - pending.ts) <= 1200L) {
                if (!pending.openLogged && LoggerConfig.VALUES.logBlocks.get()) {
                    LogEntry e = new LogEntry();
                    e.ts = System.currentTimeMillis();
                    e.dim = dim;
                    e.type = ActionType.CONTAINER_OPEN;
                    e.actorUuid = CauseContext.actorUuid(sp);
                    e.actorName = CauseContext.actorName(sp);
                    e.x = pending.pos.getX();
                    e.y = pending.pos.getY();
                    e.z = pending.pos.getZ();
                    e.deferBlockAfter(pending.blockAfter);
                    e.extra = "open menu " + BuiltInRegistries.BLOCK.getKey(level.getBlockState(pending.pos).getBlock());
                    LoggerRuntime.storage(level).append(e);
                }

                trackedMenu = true;

                BlockPos storagePos = ContainerSlotSnapshot.menuStoragePos(level, event.getContainer(), pending.pos);
                if (storagePos != null) {
                    CompoundTag beforeSlots = ContainerSlotSnapshot.snapshotTag(level, storagePos);
                    CompoundTag beforeBe = storagePos.equals(pending.pos) ? pending.beforeBe : NbtSerde.snapshotBlockEntityAt(level, storagePos);
                    if (beforeSlots != null || beforeBe != null) {
                        OPEN_CONTAINER.put(sp.getUUID(), new ContainerCtx(dim, storagePos, event.getContainer().containerId,
                                beforeSlots, beforeBe));
                    }
                }
            }
            }
        } catch (Throwable ignored) {}

        // Menus opened without a block interaction can still have a server-side backing container.
        if (wantContainers && !trackedMenu) {
            var menu = event.getContainer();
            BlockPos storagePos = ContainerSlotSnapshot.menuStoragePos(level, menu, null);
            if (storagePos != null) {
                var beforeSlots = ContainerSlotSnapshot.snapshotTag(level, storagePos);
                var beforeBe = NbtSerde.snapshotBlockEntityAt(level, storagePos);
                if (beforeSlots != null || beforeBe != null) {
                    OPEN_CONTAINER.put(sp.getUUID(), new ContainerCtx(dim, storagePos, menu.containerId, beforeSlots, beforeBe));
                    trackedMenu = true;
                    if (LoggerConfig.VALUES.logBlocks.get()) {
                        var state = level.getBlockState(storagePos);
                        var row = new LogEntry();
                        row.ts = System.currentTimeMillis();
                        row.dim = dim;
                        row.type = ActionType.CONTAINER_OPEN;
                        row.actorUuid = CauseContext.actorUuid(sp);
                        row.actorName = CauseContext.actorName(sp);
                        row.x = storagePos.getX();
                        row.y = storagePos.getY();
                        row.z = storagePos.getZ();
                        row.deferBlockAfter(state);
                        row.extra = "open menu " + BuiltInRegistries.BLOCK.getKey(state.getBlock());
                        LoggerRuntime.storage(level).append(row);
                    }
                }
            }
        }

        // 1) When player presses E while riding a vehicle with inventory.
        try {
            if (wantContainers) {
            Entity vehicle = sp.getVehicle();
            if (vehicle instanceof Container cont && !(vehicle instanceof Player)) {
                CompoundTag beforeInv = EntityContainerSerde.snapshot(cont, level.registryAccess());
                if (beforeInv != null) {
                    String entityType = EntityType.getKey(vehicle.getType()).toString();
                    logEntityContainerOpen(level, sp, vehicle, dim, entityType, beforeInv);
                    OPEN_ENTITY_CONTAINER.put(sp.getUUID(), new EntityContainerCtx(dim, vehicle.getUUID(), entityType, EntityLogIdentity.name(vehicle), beforeInv));
                    return;
                }
            }
            }
        } catch (Throwable ignored) {}

        // 2) When player shift-RMB outside: we staged it in EntityInteract.
        try {
            if (wantContainers) {
            PendingEntityContainerOpen pending = PENDING_ENTITY_CONTAINER_OPEN.remove(sp.getUUID());
            if (pending != null && pending.captureGeneration==ServerCaptureGuard.generation() && pending.dim.equals(dim) && (System.currentTimeMillis() - pending.ts) <= 1200L) {
                Entity ent = level.getEntity(pending.entityUuid);
                if (ent instanceof Container) {
                    logEntityContainerOpen(level, sp, ent, dim, pending.entityType, pending.beforeInv);
                    OPEN_ENTITY_CONTAINER.put(sp.getUUID(), new EntityContainerCtx(dim, pending.entityUuid, pending.entityType, EntityLogIdentity.name(ent), pending.beforeInv));
                    trackedMenu = true;
                }
            }
            }
        } catch (Throwable ignored) {}

        // 3) Generic GUI/menu open fallback: crafting table/anvil/villager trade/modded menus.
        // Containers already logged above as CONTAINER_OPEN/ENTITY_CONTAINER_OPEN, so do not duplicate them.
        if (!trackedMenu) {
            if (wantContainers && !isAe2Menu(event.getContainer())
                    && !com.roften.avilixlogger.compat.corpse.CorpseAudit.handles(event.getContainer())) {
                try {
                    var menu = event.getContainer();
                    CompoundTag before = GenericMenuSnapshot.snapshot(menu, level.registryAccess());
                    if (before != null) {
                        OPEN_GENERIC_MENU.put(sp.getUUID(), new GenericMenuCtx(dim, menu.containerId, menu.getClass().getName(), before));
                    }
                } catch (Throwable ignored) {}
            }
            logGuiOpenIfNeeded(level, sp, event);
        }
    }

    private static void logEntityContainerOpen(ServerLevel level, ServerPlayer sp, Entity target, String dim, String entityType, CompoundTag beforeInv) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_LOGENTITYCONTAINEROPEN.enabled()) return;
        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = dim;
        e.type = ActionType.ENTITY_CONTAINER_OPEN;
        e.actorUuid = CauseContext.actorUuid(sp);
        e.actorName = CauseContext.actorName(sp);
        e.x = target.blockPosition().getX();
        e.y = target.blockPosition().getY();
        e.z = target.blockPosition().getZ();
        EntityLogIdentity.capture(e, target);
        e.extra = "open entity container " + entityType;
        // Full entity snapshots on open are intentionally optional: NBT serialization here happens on the
        // server tick thread and becomes very expensive with 40+ online players using vehicles/NPC keepers.
        if (LoggerConfig.VALUES.storeVerboseEntitySnapshotsInMountLogs.get()) {
            try { e.deferSnapshot(LogEntry.SnapshotField.ENTITY, NbtSerde.snapshotEntity(level, target)); } catch (Throwable ignored) {}
        }
        // beforeInv is kept in OPEN_ENTITY_CONTAINER ctx
        LoggerRuntime.storage(level).append(e);
    }

    @SubscribeEvent
    public void onEntityMount(EntityMountEvent event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONENTITYMOUNT.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(3)) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getEntityMounting() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel level)) return;

        Entity ridden = event.getEntityBeingMounted();
        if (ridden == null) return;
        if (ridden instanceof Player) return;

        ActorTracker.note(ridden.getUUID(), sp.getUUID(), sp.getName().getString());

        // Log mount / dismount for vehicles (includes planes).
        if (!LoggerConfig.VALUES.logEntities.get()) return;

        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        boolean isPlane = false;
        try { isPlane = AirplanesCompatHooks.isPlaneEntity(ridden); } catch (Throwable ignored) {}

        // AirPlanesLogger parity: plane "mount" is a dedicated type.
        if (event.isMounting() && isPlane) {
            e.type = ActionType.PLANE_MOUNT;
        } else {
            e.type = event.isMounting() ? ActionType.ENTITY_MOUNT : ActionType.ENTITY_DISMOUNT;
        }
        e.actorUuid = CauseContext.actorUuid(sp);
        e.actorName = CauseContext.actorName(sp);
        e.x = ridden.blockPosition().getX();
        e.y = ridden.blockPosition().getY();
        e.z = ridden.blockPosition().getZ();
        EntityLogIdentity.capture(e, ridden);
        if (LoggerConfig.VALUES.storeVerboseEntitySnapshotsInMountLogs.get()) {
            try { e.deferSnapshot(LogEntry.SnapshotField.ENTITY, NbtSerde.snapshotEntity(level, ridden)); } catch (Throwable ignored) {}
        }
        if (event.isMounting() && isPlane) {
            e.extra = "plane mount " + e.entityType;
        } else {
            e.extra = (event.isMounting() ? "mount " : "dismount ") + e.entityType;
        }
        LoggerRuntime.storage(level).append(e);
    }

    @SubscribeEvent
    public void onLeftClickBlockInspect(PlayerInteractEvent.LeftClickBlock event) {
        if (CaptureTypePolicy.suppressed()) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel level)) return;
        if (!InspectManager.isInspecting(sp)) return;
        if (!InspectManager.isHoldingTool(sp)) return;

        BlockPos pos = event.getPos().immutable();
        BlockState state = level.getBlockState(pos);
        inspectAndSend(level, sp, pos, state);
        event.setCanceled(true);
    }


    @SubscribeEvent
    public void onContainerClose(PlayerContainerEvent.Close event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONCONTAINERCLOSE.enabled()) {
            if (event.getEntity() instanceof ServerPlayer p) {
                OPEN_CONTAINER.remove(p.getUUID());
                OPEN_ENTITY_CONTAINER.remove(p.getUUID());
                OPEN_GENERIC_MENU.remove(p.getUUID());
            }
            return;
        }
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(2)) return;
        if (!LoggerConfig.isCaptureEnabled() || !LoggerConfig.VALUES.logContainers.get()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        Level lvl = sp.level();
        if (!(lvl instanceof ServerLevel level)) return;


        // 0) Entity container close (planes / vehicles). Emit put/take deltas.
        // Capture the after snapshot on the server thread, then parse/diff it in the CPU worker.
        try {
            EntityContainerCtx ectx = OPEN_ENTITY_CONTAINER.remove(sp.getUUID());
            if (ectx != null && ectx.captureGeneration==ServerCaptureGuard.generation() && ectx.dim.equals(level.dimension().location().toString())) {
                Entity ent = level.getEntity(ectx.entityUuid);
                if (ent instanceof Container cont) {
                    CompoundTag afterInv = EntityContainerSerde.snapshot(cont, level.registryAccess());
                    if (afterInv != null) {
                        final CompoundTag capturedAfterInv = afterInv;
                        final var registryAccess = level.registryAccess();
                        final LogStorage storage = LoggerRuntime.storage(level);
                        final UUID actorUuid = null;
                        final String actorName = "SYSTEM[container interval]";
                        final BlockPos entityPos = ent.blockPosition().immutable();
                        final long timestamp = System.currentTimeMillis();
                        AsyncLogProcessor.submit(PayloadSizeEstimator.estimateTags(ectx.beforeInv, capturedAfterInv), () -> {
                            var diffs = InventoryDiffUtil.diff(ectx.beforeInv, capturedAfterInv, registryAccess);
                            if (diffs == null || diffs.isEmpty()) return;
                            long ts = timestamp;
                            for (var d : diffs) {
                                LogEntry de = new LogEntry();
                                de.ts = ts;
                                de.dim = ectx.dim;
                                de.type = (d.deltaCount() > 0) ? ActionType.CONTAINER_PUT : ActionType.CONTAINER_TAKE;
                                de.actorUuid = actorUuid;
                                de.actorName = actorName;
                                de.x = entityPos.getX();
                                de.y = entityPos.getY();
                                de.z = entityPos.getZ();
                                de.entityType = ectx.entityType;
                                de.entityUuid = ectx.entityUuid;
                                de.entityName = ectx.entityName;
                                de.count = Math.abs(d.deltaCount());
                                try {
                                    ItemStack st = d.representative().copy();
                                    st.setCount(Math.max(1, Math.abs(d.deltaCount())));
                                    de.deferSnapshot(LogEntry.SnapshotField.ITEM, NbtSerde.snapshotItemStack(st, registryAccess));
                                } catch (Throwable ignored) {}
                                de.extra = "entity container " + ectx.entityType;
                                storage.append(de);
                            }
                        });
                    }
                }
            }
        } catch (Throwable ignored) {}

        // Generic self-adaptive menu fallback. It captures non-player slots of an unknown menu,
        // including future mods, while deliberately excluding the player's own inventory slots.
        try {
            GenericMenuCtx generic = OPEN_GENERIC_MENU.remove(sp.getUUID());
            if (generic != null && generic.captureGeneration==ServerCaptureGuard.generation() && generic.dim.equals(level.dimension().location().toString())
                    && event.getContainer() != null && event.getContainer().containerId == generic.containerId) {
                CompoundTag after = GenericMenuSnapshot.snapshot(event.getContainer(), level.registryAccess());
                if (after != null) {
                    final var registryAccess = level.registryAccess();
                    final LogStorage storage = LoggerRuntime.storage(level);
                    final UUID actorUuid = null;
                    final String actorName = "SYSTEM[container interval]";
                    final long timestamp = System.currentTimeMillis();
                    AsyncLogProcessor.submit(PayloadSizeEstimator.estimateTags(generic.beforeSlots, after), () -> emitContainerChanges(
                            generic.beforeSlots, after, registryAccess, storage,
                            generic.dim, null, actorUuid, actorName,
                            "menu:" + generic.menuClass, null, timestamp));
                }
            }
        } catch (Throwable ignored) {}

        ContainerCtx ctx = OPEN_CONTAINER.remove(sp.getUUID());
        // AE2 changes are audited at the successful transfer/menu-action boundary. A BE
        // snapshot on close would double-count cell/upgrade changes and falsely attribute
        // changes caused by an import/export bus while someone merely had its GUI open.
        if (isAe2Menu(event.getContainer())) return;
        if (ctx == null || ctx.containerId != event.getContainer().containerId
                || ctx.captureGeneration!=ServerCaptureGuard.generation()) return;
        if (!ctx.dim.equals(level.dimension().location().toString()) || !WorldSnapshotAccess.readable(level,ctx.pos)) return;

        CompoundTag afterSlotsTag = ContainerSlotSnapshot.snapshotTag(level, ctx.pos);
        CompoundTag afterBeTag = NbtSerde.snapshotBlockEntityAt(level,ctx.pos);
        final BlockState capturedState = level.getBlockState(ctx.pos);
        final String blockId = BuiltInRegistries.BLOCK.getKey(capturedState.getBlock()).toString();
        final var registryAccess = level.registryAccess();
        final LogStorage storage = LoggerRuntime.storage(level);
        final UUID actorUuid = null;
        final String actorName = "SYSTEM[container interval]";
        final long timestamp = System.currentTimeMillis();
        AsyncLogProcessor.submit(PayloadSizeEstimator.estimateTags(ctx.beforeSlots, afterSlotsTag, ctx.beforeBe, afterBeTag), () -> {
            boolean slotsChanged = !java.util.Objects.equals(ctx.beforeSlots, afterSlotsTag);
            boolean beChanged = !java.util.Objects.equals(ctx.beforeBe, afterBeTag);
            if (!slotsChanged && !beChanged) return;
            String blockAfter = NbtSerde.writeBlockState(capturedState);
            String beforeSlots = slotsChanged ? NbtSerde.toSnbt(ctx.beforeSlots) : null;
            String afterSlots = slotsChanged ? NbtSerde.toSnbt(afterSlotsTag) : null;
            if (slotsChanged) emitContainerChanges(ctx.beforeSlots, afterSlotsTag, registryAccess, storage,
                    ctx.dim, ctx.pos, actorUuid, actorName, null, blockAfter, timestamp);
            LogEntry e = new LogEntry();
            e.ts = timestamp; e.dim = ctx.dim; e.type = ActionType.BLOCK_ENTITY_NBT_CHANGE;
            e.actorUuid = actorUuid; e.actorName = actorName;
            e.x = ctx.pos.getX(); e.y = ctx.pos.getY(); e.z = ctx.pos.getZ();
            e.blockAfter = blockAfter;
            if (beChanged) {
                e.beBefore = NbtSerde.toSnbt(ctx.beforeBe);
                e.beAfter = NbtSerde.toSnbt(afterBeTag);
            }
            if (slotsChanged) { e.containerSlotsBefore = beforeSlots; e.containerSlotsAfter = afterSlots; }
            e.extra = "container change " + blockId;
            storage.append(e);
        });
    }

    private static boolean isAe2Menu(Object menu) {
        for (Class<?> type = menu == null ? null : menu.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals("appeng.menu.AEBaseMenu")) return true;
        }
        return false;
    }

    /**
     * Emits normal aggregate deltas, and falls back to strict slot changes when total item counts
     * are unchanged. The fallback is what makes pure rearrangements in arbitrary mod menus visible.
     */
    /** Captures only changes inside this actual click, never the entire time a GUI was open. */
    public static MenuAction beginMenuAction(ServerPlayer player) {
        return beginMenuAction(player,"player:container_click");
    }
    public static MenuAction beginMenuAction(ServerPlayer player,String actionSource) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_BEGINMENUACTION.enabled()) return null;
        if (!CaptureTypePolicy.enabled(2) || player==null || !player.server.isSameThread() || !LoggerConfig.isCaptureEnabled() || !LoggerConfig.VALUES.logContainers.get()
                || isAe2Menu(player.containerMenu) || com.roften.avilixlogger.compat.corpse.CorpseAudit.handles(player.containerMenu) || com.roften.avilixlogger.compat.accessories.AccessoriesAudit.handles(player.containerMenu)
                || player.containerMenu.slots.size() > 4096) return null;
        try { return new MenuAction(player,actionSource); } catch (Throwable failure) { return null; }
    }

    public static final class MenuAction {
        private final long captureGeneration=ServerCaptureGuard.generation();
        private final ServerPlayer player;
        private final net.minecraft.world.inventory.AbstractContainerMenu menu;
        private final ServerLevel level;
        private final ContainerCtx block;
        private final EntityContainerCtx entity;
        private final GenericMenuCtx generic;
        private final CompoundTag before;
        private final CompoundTag beforeBe;
        private final BlockPos pos;
        private final int[] beforeProperties;
        private final String actionSource;
        private final CompoundTag playerBefore;
        private final UUID transferId;
        private final UUID coverage=CaptureCoverage.token();
        private boolean finished;
        private MenuAction(ServerPlayer player,String actionSource) {
            this.actionSource=actionSource;
            this.player = player; menu = player.containerMenu; level = player.serverLevel();
            var blockContext = OPEN_CONTAINER.get(player.getUUID());
            block = blockContext != null && blockContext.containerId == menu.containerId
                    && blockContext.dim.equals(level.dimension().location().toString()) ? blockContext : null;
            entity = OPEN_ENTITY_CONTAINER.get(player.getUUID());
            generic = OPEN_GENERIC_MENU.get(player.getUUID());
            var targetEntity = entity == null ? null : level.getEntity(entity.entityUuid);
            pos = block != null ? block.pos : targetEntity == null ? null : targetEntity.blockPosition().immutable();
            if(block!=null && !WorldSnapshotAccess.readable(level,block.pos))throw new IllegalStateException("Container chunk unloaded");
            beforeProperties=GenericMenuSnapshot.properties(menu);
            before = snapshot(); beforeBe = block == null ? null : NbtSerde.snapshotBlockEntityAt(level,block.pos);
            boolean linked=block!=null&&PlayerBlockTransfer.eligible(level,block.pos,menu,player);
            playerBefore=linked?PlayerBlockTransfer.snapshot(player,menu):null;
            transferId=linked?UUID.randomUUID():null;
            CompoundTag prior = block != null ? block.beforeSlots : entity != null ? entity.beforeInv : generic != null ? generic.beforeSlots : null;
            boolean sameGeneration=block!=null?block.captureGeneration==captureGeneration:entity!=null?entity.captureGeneration==captureGeneration:generic==null||generic.captureGeneration==captureGeneration;
            if(sameGeneration)emit(prior,before,block==null?null:block.beforeBe,beforeBe,false,true,null);
        }
        private CompoundTag snapshot() {
            if (block != null) return ContainerSlotSnapshot.snapshotTag(level, block.pos);
            if (entity != null && level.getEntity(entity.entityUuid) instanceof Container container)
                return EntityContainerSerde.snapshot(container, level.registryAccess());
            return GenericMenuSnapshot.snapshot(menu, level.registryAccess());
        }
        public void finish() {
            finish(true);
        }
        public void finish(boolean nativeSucceeded) {
            if(finished)return;finished=true;
            try { finishCaptured(nativeSucceeded); } catch (Throwable failure) {AdaptiveLogDiagnostics.adapterFailure("menu-transfer-after");}
        }
        private void finishCaptured(boolean nativeSucceeded) {
            if(captureGeneration!=ServerCaptureGuard.generation())return;
            if(block!=null && !WorldSnapshotAccess.readable(level,block.pos))return;
            emitProperties(GenericMenuSnapshot.properties(menu));
            CompoundTag after = snapshot();
            CompoundTag afterBe = block == null ? null : NbtSerde.snapshotBlockEntityAt(level,block.pos);
            var playerAfter=playerBefore==null?null:PlayerBlockTransfer.snapshot(player,menu);
            emit(before, after, beforeBe, afterBe, true,nativeSucceeded&&player.containerMenu==menu,playerAfter);
            if (block != null) { block.beforeSlots = after; block.beforeBe = afterBe;block.captureGeneration=captureGeneration; }
            if (entity != null) {entity.beforeInv = after;entity.captureGeneration=captureGeneration;}
            if (generic != null) {generic.beforeSlots = after;generic.captureGeneration=captureGeneration;}
        }
        private void emitProperties(int[] after) {
            if(beforeProperties==null || after==null || java.util.Arrays.equals(beforeProperties,after))return;
            var beforeTag=new CompoundTag();beforeTag.putIntArray("Properties",beforeProperties);
            var afterTag=new CompoundTag();afterTag.putIntArray("Properties",after);
            var row=new LogEntry();row.ts=System.currentTimeMillis();row.type=ActionType.GUI_CHANGE;
            row.actorUuid=CauseContext.actorUuid(player);row.actorName=CauseContext.actorName(player);
            BlockPos propertyPos = pos == null ? player.blockPosition() : pos;
            row.dim=level.dimension().location().toString();row.x=propertyPos.getX();row.y=propertyPos.getY();row.z=propertyPos.getZ();row.source=actionSource;
            row.extra="menu="+menu.getClass().getName()+"; synchronized properties; audit only";
            row.deferSnapshot(LogEntry.SnapshotField.BE_BEFORE,beforeTag);row.deferSnapshot(LogEntry.SnapshotField.BE_AFTER,afterTag);
            LoggerRuntime.storage(level).append(row);
        }
        private void emit(CompoundTag before, CompoundTag after, CompoundTag beforeBe, CompoundTag afterBe, boolean direct,boolean nativeSucceeded,CompoundTag playerAfter) {
            if (before == null || after == null) return;
            final UUID actor = direct ? CauseContext.actorUuid(player) : null;
            final String name = direct ? CauseContext.actorName(player) : "SYSTEM[container interval]";
            final String source = direct ? actionSource : "system:container_interval";
            final String dim = level.dimension().location().toString();
            final long timestamp = System.currentTimeMillis();
            final var access = level.registryAccess();
            final var storage = LoggerRuntime.storage(level);
            final var state = block == null ? null : level.getBlockState(block.pos);
            final boolean blockContainer=block!=null;
            final BlockPos actionPos=pos;
            final var transfer=direct&&transferId!=null?new PlayerBlockTransfer.Capture(transferId,player.getUUID(),dim,actionPos,
                    menu.getClass().getName(),playerBefore,playerAfter,nativeSucceeded&&coverage!=null&&coverage.equals(CaptureCoverage.token()),coverage):null;
            AsyncLogProcessor.submit(PayloadSizeEstimator.estimateTags(before, after, beforeBe, afterBe,
                    transfer==null?null:transfer.before(),transfer==null?null:transfer.after()), () -> {
                if (java.util.Objects.equals(before, after) && java.util.Objects.equals(beforeBe, afterBe)) return;
                String blockState = state == null ? null : NbtSerde.writeBlockState(state);
                emitContainerChanges(before, after, access, storage, dim, actionPos, actor, name, source, blockState, timestamp);
                if (blockContainer) {
                    LogEntry row = new LogEntry(); row.ts = timestamp; row.dim = dim; row.type = ActionType.BLOCK_ENTITY_NBT_CHANGE;
                    row.actorUuid = actor; row.actorName = name; row.source = source;
                    row.x = actionPos.getX(); row.y = actionPos.getY(); row.z = actionPos.getZ(); row.blockAfter = blockState;
                    row.containerSlotsBefore = NbtSerde.toSnbt(before); row.containerSlotsAfter = NbtSerde.toSnbt(after);
                    row.beBefore = NbtSerde.toSnbt(beforeBe); row.beAfter = NbtSerde.toSnbt(afterBe);
                    row.extra = direct ? "synchronous menu action" : "unconfirmed changes between menu actions";
                    PlayerBlockTransfer.attach(row,transfer,before,after);
                    storage.append(row);
                }
            });
        }
    }

    private static void emitContainerChanges(
            CompoundTag beforeSlots,
            CompoundTag afterSlots,
            net.minecraft.core.HolderLookup.Provider registryAccess,
            LogStorage storage,
            String dim,
            BlockPos pos,
            UUID actorUuid,
            String actorName,
            String source,
            String blockAfter, long timestamp) {
        for (var change : ContainerSlotDiffUtil.diffSlots(beforeSlots, afterSlots, registryAccess)) {
            var before=change.before();var after=change.after();
            var address=ContainerSlotSnapshot.sourceForSlot(afterSlots,change.slot());
            if(address==null)address=ContainerSlotSnapshot.sourceForSlot(beforeSlots,change.slot());
            var actual=address==null?pos:new BlockPos(address.getInt("X"),address.getInt("Y"),address.getInt("Z"));
            String actualBlock=address==null?blockAfter:address.getCompound("BlockState").toString();
            int delta=after.getCount()-before.getCount();
            if(!before.isEmpty()&&!after.isEmpty()&&ItemStack.isSameItemSameComponents(before,after)) {
                if(delta!=0)appendStorageSlot(storage,registryAccess,timestamp,dim,actual,actorUuid,actorName,source,actualBlock,
                    change.slot(),address,before,after,delta>0?ActionType.CONTAINER_PUT:ActionType.CONTAINER_TAKE,delta>0?after:before,Math.abs(delta));
            } else {
                if(!before.isEmpty())appendStorageSlot(storage,registryAccess,timestamp,dim,actual,actorUuid,actorName,source,actualBlock,
                    change.slot(),address,before,after,ActionType.CONTAINER_TAKE,before,before.getCount());
                if(!after.isEmpty())appendStorageSlot(storage,registryAccess,timestamp,dim,actual,actorUuid,actorName,source,actualBlock,
                    change.slot(),address,before,after,ActionType.CONTAINER_PUT,after,after.getCount());
            }
        }
    }

    private static void appendStorageSlot(LogStorage storage,net.minecraft.core.HolderLookup.Provider access,long ts,String dim,BlockPos pos,
            UUID actor,String name,String source,String block,int slot,CompoundTag address,ItemStack before,ItemStack after,ActionType type,ItemStack item,int count) {
        var normalized=item.copy();normalized.setCount(1);
        var row=containerDeltaEntry(ts,dim,pos,actor,name,source,block,type,NbtSerde.writeItemStackHotPath(normalized,access),count,
            "container slot "+slot+"; before="+before.getCount()+"; after="+after.getCount()+"; position="
                    +(pos==null?"unknown":address==null?"interface-target":"physical-container"));
        var evidence=new CompoundTag();var detail=new CompoundTag();detail.putInt("Slot",slot);
        detail.putInt("LocalSlot",address==null?slot:slot-address.getInt("FirstSlot"));detail.putBoolean("PhysicalAddressKnown",address!=null);
        detail.putInt("BeforeCount",before.getCount());detail.putInt("AfterCount",after.getCount());
        detail.put("Before",before.saveOptional(access));detail.put("After",after.saveOptional(access));
        if(address!=null)detail.put("Address",address.copy());
        evidence.put("StorageSlot",detail);row.beAfter=NbtSerde.toSnbt(evidence);storage.append(row);
    }

    private static LogEntry containerDeltaEntry(
            long ts, String dim, BlockPos pos, UUID actorUuid, String actorName,
            String source, String blockAfter, ActionType type, String itemSnbt, int count, String extra) {
        LogEntry entry = new LogEntry();
        entry.ts = ts;
        entry.dim = pos == null ? "*" : dim;
        entry.type = type;
        entry.actorUuid = actorUuid;
        entry.actorName = actorName;
        if (pos != null) {
            entry.x = pos.getX();
            entry.y = pos.getY();
            entry.z = pos.getZ();
        }
        entry.source = source;
        entry.blockAfter = blockAfter;
        entry.itemStackNbt = itemSnbt;
        entry.count = Math.max(1, count);
        entry.extra = extra;
        return entry;
    }

    
    /**
     * NeoForge 21.1.x делает LivingDamageEvent абстрактным. Подписываться нужно на конкретную фазу.
     * Используем Pre, чтобы поймать значение урона до финализации смерти.
     */
    @SubscribeEvent
    public void onEntityHurtPreDeath(LivingDamageEvent.Pre event) {
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(3)) return;
        if (!LoggerConfig.isCaptureEnabled() || !LoggerConfig.VALUES.logEntities.get()) return;
        if (!(event.getEntity().level() instanceof ServerLevel level)) return;

        // Projectile hit via damage source (entity hits). This also covers player victims.
        if (CaptureHandlers.PROJECTILE_DAMAGE.enabled()) logProjectileDamageHitIfNeeded(level, event);

        if (!CaptureHandlers.ENTITY_DEATH.enabled() || event.getEntity() instanceof Player) return;

        // Сохраняем снимок ДО применения смертельного урона, чтобы откат возвращал сущность "живой".
        try {
            float hp = event.getEntity().getHealth();
            float dmg = event.getNewDamage();
            if (hp > 0.0f && (hp - dmg) <= 0.0f) {
                String dim = level.dimension().location().toString();
                CompoundTag nbt = NbtSerde.snapshotEntity(level, event.getEntity());
                if (nbt != null) {
                    // Snapshot meta helps later if we want to respawn at the same spot/type
                    var ent = event.getEntity();
                    PRE_DEATH.put(ent.getUUID(), new PreDeathSnapshot(
                            System.currentTimeMillis(),
                            dim,
                            ent.blockPosition().getX(), ent.blockPosition().getY(), ent.blockPosition().getZ(),
                            EntityType.getKey(ent.getType()).toString(),
                            ent.getUUID(),
                            nbt
                    ));
                }
            }
        } catch (Throwable ignored) {}
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onEntityDeath(LivingDeathEvent event) {
        if (!CaptureHandlers.ENTITY_DEATH.enabled()) {
            PRE_DEATH.remove(event.getEntity().getUUID());
            return;
        }
        if (CaptureTypePolicy.suppressed()) return;
        // Players are observed once in ServerPlayer.die, after all death cancellations.
        if (event.getEntity() instanceof ServerPlayer || !CaptureTypePolicy.enabled(3)) return;
        if (!LoggerConfig.isCaptureEnabled() || !LoggerConfig.VALUES.logEntities.get()) return;
        if (!(event.getEntity().level() instanceof ServerLevel level)) return;
        var victim = event.getEntity();
        Entity killer = event.getSource().getEntity();
        UUID actorUuid = null;
        String actorName = null;
        if (killer instanceof Player p) {
            if (CreateActorContext.isTechnicalPlayer(p)) {
                var actor = CreateActorContext.current(); actorUuid = actor.owner(); actorName = actor.ownerName();
            } else { actorUuid = p.getUUID(); actorName = p.getName().getString(); }
        }
        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        e.type = ActionType.ENTITY_DEATH;
        e.actorUuid = actorUuid; e.actorName = actorName;
        var createOrigin = CreateEntityOrigin.read(event.getSource().getDirectEntity());
        if(createOrigin!=null){e.source=createOrigin.source();e.actorUuid=createOrigin.owner();e.actorName=createOrigin.ownerName();}
        e.x = victim.blockPosition().getX(); e.y = victim.blockPosition().getY(); e.z = victim.blockPosition().getZ();
        EntityLogIdentity.capture(e, victim);
        CompoundTag preNbt = null;
        if (!(victim instanceof Player)) {
            PreDeathSnapshot snap = PRE_DEATH.remove(victim.getUUID());
            if (snap != null && snap.entityNbt != null && snap.dim != null && snap.dim.equals(e.dim) && (System.currentTimeMillis() - snap.ts) <= 5000L) preNbt = snap.entityNbt;
        }
        e.deferSnapshot(LogEntry.SnapshotField.ENTITY, preNbt != null ? preNbt : NbtSerde.snapshotEntity(level, victim));
        e.extra=DeathLogDetails.capture(victim,event.getSource(),event.getSource().getLocalizedDeathMessage(victim).getString());
        WeaponCombatAudit.death(e,victim,event.getSource());
        LoggerRuntime.storage(level).append(e);
    }

    private static void recordPlayerDrop(ServerLevel level, ServerPlayer player, int x, int y, int z, ItemStack stack, long now) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_RECORDPLAYERDROP.enabled()) return;
        if (level == null || player == null || stack == null || stack.isEmpty()) return;
        CompoundTag tag = NbtSerde.snapshotItemStack(stack, level.registryAccess());
        if (tag == null) return;
        tag.putInt("count", 1);
        tag.remove("Count");
        LogEntry entry = new LogEntry();
        entry.ts = now;
        entry.type = ActionType.ITEM_DROP;
        entry.actorUuid = CauseContext.actorUuid(player); entry.actorName = CauseContext.actorName(player);
        entry.dim = level.dimension().location().toString();
        entry.x = x; entry.y = y; entry.z = z;
        entry.count = stack.getCount(); entry.extra = "drop";
        entry.aggregateDrop = true;
        entry.deferSnapshot(LogEntry.SnapshotField.ITEM, tag);
        LoggerRuntime.storage(level).append(entry);
    }

@SubscribeEvent
    public void onItemToss(ItemTossEvent event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONITEMTOSS.enabled()
                || !CaptureHandlers.CORE_LOGGEREVENTHANDLERS_RECORDPLAYERDROP.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(4)) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (com.roften.avilixlogger.compat.blockpack.BlockPackJoinGiftAudit.active()) return;
        Player pl = event.getPlayer();
        if (!(pl instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel level)) return;

        ItemEntity ie = event.getEntity();
        if (ie == null) return;

        long now = System.currentTimeMillis();
        String dedupKey = sp.getUUID() + ":" + ie.getUUID();
        if (!shouldLogRecent(RECENT_DROPS, dedupKey, now, 250L)) return;

        ItemStack st = ie.getItem();
        if (st == null || st.isEmpty()) return;

        // Aggregate Q-spam into a single logical drop entry.
        recordPlayerDrop(level, sp, ie.blockPosition().getX(), ie.blockPosition().getY(), ie.blockPosition().getZ(), st, now);

    }

@SubscribeEvent
    public void onEntitySpawn(EntityJoinLevelEvent event) {
        if (!CaptureHandlers.ENTITY_SPAWN.enabled()) return;
        if (!(event.getLevel() instanceof ServerLevel level) || CaptureTypePolicy.suppressed()) return;
        Entity ent = event.getEntity();
        // Item drops remain independent when generic entity capture is switched off.
        if (!CaptureTypePolicy.enabled(3) && !(ent instanceof ItemEntity && CaptureTypePolicy.enabled(4))) return;
        if (ent instanceof Player) return;
        if (CartAuditContext.restoring()) return;
        if (!LoggerConfig.isCaptureEnabled() || (!LoggerConfig.VALUES.logEntities.get() && CartAuditContext.current()==null
                && CreateContraptionKind.id(MutationSourceResolver.resolveExternalSource())==null)) return;
        if (ent instanceof com.roften.avilixlogger.compat.create.CartEntityAccess a && a.avilixlogger$mountedState() != null) return;
        if (ent instanceof AbstractMinecart && ent.getPersistentData().contains("AvilixCartAudit")) return;

        if (com.roften.avilixlogger.compat.corpse.CorpseLifecycleAudit.handles(ent)) {
            com.roften.avilixlogger.compat.corpse.CorpseLifecycleAudit.joined(ent, event.loadedFromDisk()); return;
        }
        if (ent instanceof ItemEntity corpseDrop && com.roften.avilixlogger.compat.corpse.CorpseLifecycleAudit.dropped(corpseDrop)) return;
        if (ent instanceof ItemEntity accessoryDrop && com.roften.avilixlogger.compat.accessories.AccessoriesAudit.dropped(accessoryDrop)) return;

        // Tag Create-related minecarts/entities with owner info (best-effort).
        try { CreateOwnershipTracker.onEntityJoin(event); } catch (Throwable ignored) {}

        if(CreateSupport.available()&&com.roften.avilixlogger.compat.create.CreateLifecycleAudit.handles(ent))return;

        // 1) ItemEntity spawn: player drops and exact construction effects.
        if (ent instanceof ItemEntity itemEnt) {
            if (com.roften.avilixlogger.compat.blockpack.BlockPackJoinGiftAudit.active()) return;
            var createOrigin=CreateEntityOrigin.context();
            if(createOrigin!=null) {
                if (!CaptureTypePolicy.enabled(3)) return;
                CreateEntityOrigin.capture(itemEnt);
                LogEntry drop=new LogEntry();drop.ts=System.currentTimeMillis();drop.type=ActionType.ENTITY_SPAWN;drop.dim=level.dimension().location().toString();drop.entityUuid=itemEnt.getUUID();drop.entityType="minecraft:item";
                drop.x=itemEnt.blockPosition().getX();drop.y=itemEnt.blockPosition().getY();drop.z=itemEnt.blockPosition().getZ();drop.source=createOrigin.source();drop.actorUuid=null;drop.actorName="SYSTEM";drop.count=itemEnt.getItem().getCount();drop.extra="construction work: world item drop";
                var actor=CauseContext.peek();if(actor!=null && actor.actorUuid()!=null){drop.actorUuid=actor.actorUuid();drop.actorName=actor.actorName();}
                drop.deferSnapshot(LogEntry.SnapshotField.ITEM,NbtSerde.snapshotItemStack(itemEnt.getItem(),level.registryAccess()));drop.deferSnapshot(LogEntry.SnapshotField.ENTITY,NbtSerde.snapshotEntity(level,itemEnt));LogIdGenerator.ensure(drop);LoggerRuntime.storage(level).append(drop);return;
            }
            if (event.loadedFromDisk() || !CaptureTypePolicy.enabled(4)
                    || !CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONITEMTOSS.enabled()
                    || !CaptureHandlers.CORE_LOGGEREVENTHANDLERS_RECORDPLAYERDROP.enabled()) return;
            java.util.UUID throwerUuid = getItemEntityThrowerUuid(itemEnt);
            if (throwerUuid == null) return;

            long now = System.currentTimeMillis();
            String dedupKey = throwerUuid + ":" + itemEnt.getUUID();
            if (!shouldLogRecent(RECENT_DROPS, dedupKey, now, 250L)) return;

            Player thrower = level.getPlayerByUUID(throwerUuid);
            ItemStack st = itemEnt.getItem();
            CauseContext.Cause directCause = CauseContext.peek();
            boolean directThrow = directCause != null && throwerUuid.equals(directCause.actorUuid());

            // A stored thrower UUID can outlive the action that created this item entity.
            // Only an exact current action (or the ItemTossEvent above) proves a player drop.
            if (directThrow && thrower instanceof ServerPlayer sp2) {
                recordPlayerDrop(level, sp2, itemEnt.blockPosition().getX(), itemEnt.blockPosition().getY(), itemEnt.blockPosition().getZ(), st, now);
                return;
            }

            String throwerName = directThrow ? directCause.actorName() : null;

            LogEntry e = new LogEntry();
            e.ts = now;
            e.dim = level.dimension().location().toString();
            e.type = ActionType.ITEM_DROP;
            e.actorUuid = directThrow ? throwerUuid : null;
            e.actorName = directThrow ? throwerName : "SYSTEM[item_spawn]";
            if (!directThrow) e.source = "system:item_spawn";
            e.x = itemEnt.blockPosition().getX();
            e.y = itemEnt.blockPosition().getY();
            e.z = itemEnt.blockPosition().getZ();
            e.deferSnapshot(LogEntry.SnapshotField.ITEM, NbtSerde.snapshotItemStack(st, level.registryAccess()));
            e.count = st.getCount();
            e.extra = "drop " + BuiltInRegistries.ITEM.getKey(st.getItem());
            LoggerRuntime.storage(level).append(e);
            return;

        }

        // 2) Projectiles: arrows, crossbow bolts, thrown potions, tridents, snowballs, etc.
        if (ent instanceof Projectile projectile) {
            logProjectileShootIfNeeded(level, projectile);
            return;
        }

        // 3) Generic entities. Natural living spawns stay quiet, while any entity created inside
        // a player action or an arbitrary external mod call is captured automatically.
        if(event.loadedFromDisk())return; // Loading an existing UUID is not another birth.
        if (ent instanceof ExperienceOrb) return;
        CauseContext.Cause cause = CauseContext.peek();
        String mutationSource = MutationSourceResolver.resolveExternalSource();
        if(cause!=null && CreateContraptionKind.id(mutationSource)==null)mutationSource=null;
        if (MutationSourceResolver.VANILLA_SIMULATION.equals(mutationSource)) mutationSource = null;
        if (mutationSource == null && cause == null) mutationSource = MutationSourceResolver.sourceFor(ent);
        boolean miscEntity = ent.getType().getCategory() == MobCategory.MISC;
        if (!miscEntity && cause == null && mutationSource == null && !EntityRecoveryEvidence.summoning()) return;

        boolean isPlane = false;
        try { isPlane = AirplanesCompatHooks.isPlaneEntity(ent); } catch (Throwable ignored) {}

        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        // AirPlanesLogger parity: plane placement is its own type.
        e.type = isPlane ? ActionType.PLANE_PLACE : ActionType.ENTITY_SPAWN;
        e.actorUuid = null;
        e.actorName = null;
        e.x = ent.blockPosition().getX();
        e.y = ent.blockPosition().getY();
        e.z = ent.blockPosition().getZ();
        EntityLogIdentity.capture(e, ent);
        CompoundTag entityTag = NbtSerde.snapshotEntity(level, ent);
        EntityRecoveryEvidence.capture(entityTag,ent,level,cause);
        e.deferSnapshot(LogEntry.SnapshotField.ENTITY, entityTag);
        e.source = mutationSource != null ? mutationSource
                : (cause != null ? "player:" + cause.kind().name().toLowerCase(java.util.Locale.ROOT) : null);
        if (cause != null && cause.actorUuid() != null) {
            e.actorUuid = cause.actorUuid();
            e.actorName = cause.actorName();
        }

        if (isPlane) {
            String ownerName = null;
            String ownerUuid = null;
            String planeName = null;
            String customName = null;
            try {
                var tag = entityTag;
                ownerName = com.roften.avilixlogger.compat.airplanes.AirplanesCompatHooks.ownerNameFromTag(tag);
                ownerUuid = com.roften.avilixlogger.compat.airplanes.AirplanesCompatHooks.ownerUuidFromTag(tag);

                // Best-effort plane name for display/search.
                // - planeName: the current in-game display name (localized if no custom name)
                // - customName: if present (entity CustomName JSON)
                try {
                    planeName = ent.getDisplayName() != null ? ent.getDisplayName().getString() : null;
                } catch (Throwable ignored2) {}
                try {
                    if (tag != null && tag.contains("CustomName")) {
                        customName = tag.getString("CustomName");
                    }
                } catch (Throwable ignored2) {}
            } catch (Throwable ignored) {}

            String safePlaneId = (e.entityType == null ? "" : e.entityType);
            String safePlaneName = (planeName == null ? "" : planeName).replace("\\", "\\\\").replace("\"", "\\\"");
            String safeCustom = (customName == null ? "" : customName).replace("\\", "\\\\").replace("\"", "\\\"");
            String safeOwnerName = (ownerName == null ? "" : ownerName).replace("\\", "\\\\").replace("\"", "\\\"");
            String safeOwnerUuid = (ownerUuid == null ? "" : ownerUuid).replace("\\", "\\\\").replace("\"", "\\\"");
            e.extra = "{\"kind\":\"plane_place\",\"planeId\":\"" + safePlaneId + "\",\"planeName\":\"" + safePlaneName + "\",\"customName\":\"" + safeCustom + "\",\"ownerName\":\"" + safeOwnerName + "\",\"ownerUuid\":\"" + safeOwnerUuid + "\"}";
        } else {
            e.extra = "spawn " + e.entityType;
        }
        LoggerRuntime.storage(level).append(e);
    }
    
    @SubscribeEvent
    public void onItemPickup(ItemEntityPickupEvent.Pre event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONITEMPICKUP.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(4)) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getPlayer().level() instanceof ServerLevel level)) return;

        // Some mods/edge-cases trigger multiple pickup pre-events for the same item.
        // Also avoid counting immediate re-pickup of a freshly dropped item as a "pickup".
        Player pl = event.getPlayer();
        if (pl == null) return;

        // В Post-событии ItemEntity уже может быть удалён/обнулён, поэтому берём стек ДО подбора.
        ItemEntity ie = event.getItemEntity();
        if (ie == null) return;
        // Tagged cart loot is logged after native pickup with exact slots and actual picked count.
        if (com.roften.avilixlogger.compat.create.CartLootTransferAudit.capturing(ie)) return;

        // 1) Dedup within a short window.
        long now = System.currentTimeMillis();
        String dedupKey = pl.getUUID() + ":" + ie.getUUID();
        if (!shouldLogRecent(RECENT_PICKUPS, dedupKey, now, 250L)) return;

        // 2) Ignore events while pickup delay is active (often happens around toss/spawn).
        if (getPickupDelayCompat(ie) > 0) return;

        // 3) Ignore instant pickup of own freshly thrown item (toss can trigger pickup hooks).
        java.util.UUID thrower = getItemEntityThrowerUuid(ie);
        if (thrower != null && thrower.equals(pl.getUUID())) {
            int ageTicks = getEntityAgeTicksCompat(ie);
            if (ageTicks >= 0 && ageTicks < 20) return;
        }

        ItemStack st = ie.getItem();
        if (st == null || st.isEmpty()) return;
        ItemStack snap = st.copy();

        // Planes: log as a dedicated action type (AirPlanesLogger parity).
        boolean isPlaneItem = false;
        try { isPlaneItem = com.roften.avilixlogger.compat.airplanes.AirplanesCompatHooks.isPlaneItem(snap); } catch (Throwable ignored) {}
        if (isPlaneItem) {
            LogEntry pe = new LogEntry();
            pe.ts = System.currentTimeMillis();
            pe.dim = level.dimension().location().toString();
            pe.type = ActionType.PLANE_PICKUP;
            pe.actorUuid = CauseContext.actorUuid(pl);
            pe.actorName = CauseContext.actorName(pl);
            pe.x = ie.blockPosition().getX();
            pe.y = ie.blockPosition().getY();
            pe.z = ie.blockPosition().getZ();
            pe.deferSnapshot(LogEntry.SnapshotField.ITEM, NbtSerde.snapshotItemStack(snap, level.registryAccess()));
            pe.count = snap.getCount();

            // Put owner + plane info into extra for easy filtering.
            try {
                var ot = com.roften.avilixlogger.compat.airplanes.AirplanesCompatHooks.getOwnerTag(snap);
                String on = com.roften.avilixlogger.compat.airplanes.AirplanesCompatHooks.ownerNameFromTag(ot);
                String ou = com.roften.avilixlogger.compat.airplanes.AirplanesCompatHooks.ownerUuidFromTag(ot);
                String planeName = null;
                String customName = null;
                try {
                    planeName = snap.getHoverName() != null ? snap.getHoverName().getString() : null;
                    if (snap.has(DataComponents.CUSTOM_NAME)) customName = snap.getHoverName().getString();
                } catch (Throwable ignored2) {}
                String planeId = "";
                try {
                    planeId = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(snap.getItem()).toString();
                } catch (Throwable ignored2) {}

                String safePlaneId = (planeId == null ? "" : planeId).replace("\\", "\\\\").replace("\"", "\\\"");
                String safePlaneName = (planeName == null ? "" : planeName).replace("\\", "\\\\").replace("\"", "\\\"");
                String safeCustom = (customName == null ? "" : customName).replace("\\", "\\\\").replace("\"", "\\\"");
                String safeName = (on == null ? "" : on).replace("\\", "\\\\").replace("\"", "\\\"");
                String safeUuid = (ou == null ? "" : ou).replace("\\", "\\\\").replace("\"", "\\\"");
                pe.extra = "{\"kind\":\"plane_pickup\",\"planeId\":\"" + safePlaneId + "\",\"planeName\":\"" + safePlaneName + "\",\"customName\":\"" + safeCustom + "\",\"ownerName\":\"" + safeName + "\",\"ownerUuid\":\"" + safeUuid + "\"}";
            } catch (Throwable ignored) {
                pe.extra = "{\"kind\":\"plane_pickup\"}";
            }

            LoggerRuntime.storage(level).append(pe);
            return; // avoid duplicate ITEM_PICKUP
        }
        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        e.type = ActionType.ITEM_PICKUP;
        e.actorUuid = CauseContext.actorUuid(pl);
        e.actorName = CauseContext.actorName(pl);
        e.x = ie.blockPosition().getX();
        e.y = ie.blockPosition().getY();
        e.z = ie.blockPosition().getZ();
        e.deferSnapshot(LogEntry.SnapshotField.ITEM, NbtSerde.snapshotItemStack(snap, level.registryAccess()));
        e.count = snap.getCount();
        e.extra = "pickup " + BuiltInRegistries.ITEM.getKey(snap.getItem()) + " x" + snap.getCount();
        if(ie.getPersistentData().hasUUID("AvilixCartDrop")){e.source=CartAuditContext.prefix(ie.getPersistentData().getUUID("AvilixCartDrop"))+"loot_pickup:0";e.entityUuid=ie.getUUID();}
        LoggerRuntime.storage(level).append(e);
    }


    @SubscribeEvent
    public void onItemUseStart(LivingEntityUseItemEvent.Start event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONITEMUSESTART.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(4)) return;
        if (!LoggerConfig.isCaptureEnabled() || !isEnabled(LoggerConfig.VALUES.logItemUsePhases)) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel level)) return;

        ItemStack used = ItemStack.EMPTY;
        try { used = event.getItem(); } catch (Throwable ignored) {}
        if (!shouldLogUsePhaseItem(used)) return;

        try { RecentPlayerActionTracker.note(level, sp, sp.blockPosition(), RecentPlayerActionTracker.ActionKind.RIGHT_CLICK_ITEM, used); } catch (Throwable ignored) {}
        logItemUsePhase(level, sp, used, ActionType.ITEM_USE_START, "start_use");
    }

    @SubscribeEvent
    public void onItemUseStop(LivingEntityUseItemEvent.Stop event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONITEMUSESTOP.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(4)) return;
        if (!LoggerConfig.isCaptureEnabled() || !isEnabled(LoggerConfig.VALUES.logItemUsePhases)) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel level)) return;

        ItemStack used = ItemStack.EMPTY;
        try { used = event.getItem(); } catch (Throwable ignored) {}
        if (!shouldLogUsePhaseItem(used)) return;

        logItemUsePhase(level, sp, used, ActionType.ITEM_USE_STOP, "stop_use remaining=" + safeObjectString(callNoArg(event, "getDuration")));
    }


    @SubscribeEvent
    public void onItemUseFinish(LivingEntityUseItemEvent.Finish event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONITEMUSEFINISH.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(4)) return;
        if (!LoggerConfig.isCaptureEnabled() || !isEnabled(LoggerConfig.VALUES.logItemConsume)) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel level)) return;

        ItemStack used = ItemStack.EMPTY;
        try { used = event.getItem(); } catch (Throwable ignored) {}
        if (used == null || used.isEmpty()) return;

        String itemId = itemIdOf(used);
        if (!shouldLogGeneric(sp, "ITEM_CONSUME:" + itemId, genericCooldownMs())) return;

        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        e.type = ActionType.ITEM_CONSUME;
        e.actorUuid = CauseContext.actorUuid(sp);
        e.actorName = CauseContext.actorName(sp);
        e.x = sp.blockPosition().getX();
        e.y = sp.blockPosition().getY();
        e.z = sp.blockPosition().getZ();
        try { e.deferSnapshot(LogEntry.SnapshotField.ITEM, NbtSerde.snapshotItemStack(used.copy(), level.registryAccess())); } catch (Throwable ignored) {}
        e.count = Math.max(1, used.getCount());
        e.extra = "consume " + itemId;
        LoggerRuntime.storage(level).append(e);
    }

    @SubscribeEvent
    public void onItemCrafted(PlayerEvent.ItemCraftedEvent event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONITEMCRAFTED.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(4)) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getEntity().level() instanceof ServerLevel level)) return;
        if (event.getEntity() == null) return;

        ItemStack crafted = event.getCrafting();
        if (crafted == null || crafted.isEmpty()) return;

        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        e.type = ActionType.ITEM_CRAFT;
        e.actorUuid = event.getEntity().getUUID();
        e.actorName = event.getEntity().getName().getString();
        e.x = event.getEntity().blockPosition().getX();
        e.y = event.getEntity().blockPosition().getY();
        e.z = event.getEntity().blockPosition().getZ();
        e.deferSnapshot(LogEntry.SnapshotField.ITEM, NbtSerde.snapshotItemStack(crafted, level.registryAccess()));
        e.count = crafted.getCount();
        e.extra = "craft " + BuiltInRegistries.ITEM.getKey(crafted.getItem()) + " x" + crafted.getCount();

        LoggerRuntime.storage(level).append(e);
    }

    @SubscribeEvent
    public void onItemSmelted(PlayerEvent.ItemSmeltedEvent event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONITEMSMELTED.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(4)) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getEntity().level() instanceof ServerLevel level)) return;

        ItemStack smelted = event.getSmelting();
        if (smelted == null || smelted.isEmpty()) return;

        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        e.type = ActionType.ITEM_SMELT;
        e.actorUuid = event.getEntity().getUUID();
        e.actorName = event.getEntity().getName().getString();
        e.x = event.getEntity().blockPosition().getX();
        e.y = event.getEntity().blockPosition().getY();
        e.z = event.getEntity().blockPosition().getZ();
        e.deferSnapshot(LogEntry.SnapshotField.ITEM, NbtSerde.snapshotItemStack(smelted, level.registryAccess()));
        e.count = smelted.getCount();
        e.extra = "smelt " + BuiltInRegistries.ITEM.getKey(smelted.getItem()) + " x" + smelted.getCount();
        LoggerRuntime.storage(level).append(e);
    }

    @SubscribeEvent
    public void onMerchantTrade(net.neoforged.neoforge.event.entity.player.TradeWithVillagerEvent event) {
        if (CaptureTypePolicy.suppressed()) return; ItemTransactionAudit.onTrade(event); }

    @SubscribeEvent
    public void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (!CaptureHandlers.PLAYER_JOIN.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getEntity().level() instanceof ServerLevel level)) return;

        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        e.type = ActionType.PLAYER_JOIN;
        e.actorUuid = event.getEntity().getUUID();
        e.actorName = event.getEntity().getName().getString();
        e.x = event.getEntity().blockPosition().getX();
        e.y = event.getEntity().blockPosition().getY();
        e.z = event.getEntity().blockPosition().getZ();
        e.extra = "join";
        LoggerRuntime.storage(level).append(e);
    }

    @SubscribeEvent
    public void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (CaptureTypePolicy.suppressed()) return;
        com.roften.avilixlogger.compat.industry.IndustrialTools.player(event.getEntity());
        UUID playerId = event.getEntity().getUUID();
        OPEN_CONTAINER.remove(playerId);
        PENDING_BLOCK_CONTAINER_OPEN.remove(playerId);
        OPEN_ENTITY_CONTAINER.remove(playerId);
        PENDING_ENTITY_CONTAINER_OPEN.remove(playerId);
        OPEN_GENERIC_MENU.remove(playerId);
        ChatAuditLogger.discardPlayer(playerId);
        RecentPlayerActionTracker.discard(playerId);

        if (!CaptureHandlers.PLAYER_LEAVE.enabled()) return;

        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getEntity().level() instanceof ServerLevel level)) return;

        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        e.type = ActionType.PLAYER_LEAVE;
        e.actorUuid = playerId;
        e.actorName = event.getEntity().getName().getString();
        e.x = event.getEntity().blockPosition().getX();
        e.y = event.getEntity().blockPosition().getY();
        e.z = event.getEntity().blockPosition().getZ();
        e.extra = "leave";
        LoggerRuntime.storage(level).append(e);
    }


    @SubscribeEvent
    public void onPlayerChangedDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (!CaptureHandlers.PLAYER_DIMENSION.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(3)) return;
        if (!LoggerConfig.isCaptureEnabled() || !isEnabled(LoggerConfig.VALUES.logPlayerLifecycle)) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel level)) return;

        String from = safeResourceKeyString(callNoArg(event, "getFrom"));
        String to = safeResourceKeyString(callNoArg(event, "getTo"));
        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        e.type = ActionType.PLAYER_DIMENSION_CHANGE;
        e.actorUuid = CauseContext.actorUuid(sp);
        e.actorName = CauseContext.actorName(sp);
        e.x = sp.blockPosition().getX();
        e.y = sp.blockPosition().getY();
        e.z = sp.blockPosition().getZ();
        e.extra = "dimension_change from=" + from + " to=" + to;
        LoggerRuntime.storage(level).append(e);
    }

    @SubscribeEvent
    public void onPlayerRespawn(PlayerEvent.PlayerRespawnEvent event) {
        if (!CaptureHandlers.PLAYER_RESPAWN.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(3)) return;
        if (!LoggerConfig.isCaptureEnabled() || !isEnabled(LoggerConfig.VALUES.logPlayerLifecycle)) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel level)) return;

        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        e.type = ActionType.PLAYER_RESPAWN;
        e.actorUuid = CauseContext.actorUuid(sp);
        e.actorName = CauseContext.actorName(sp);
        e.x = sp.blockPosition().getX();
        e.y = sp.blockPosition().getY();
        e.z = sp.blockPosition().getZ();
        Object end = callNoArg(event, "isEndConquered");
        e.extra = (end instanceof Boolean b && b) ? "respawn end_conquered" : "respawn";
        LoggerRuntime.storage(level).append(e);
    }


    @SubscribeEvent
    public void onProjectileImpact(ProjectileImpactEvent event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_ONPROJECTILEIMPACT.enabled()) return;
        if (CaptureTypePolicy.suppressed()) return;
        if (!CaptureTypePolicy.enabled(3) || !CaptureTypePolicy.enabled(4)) return;
        if (!LoggerConfig.isCaptureEnabled() || !isEnabled(LoggerConfig.VALUES.logProjectileHits)) return;

        Object projectileObj = callNoArg(event, "getProjectile");
        if (!(projectileObj instanceof Projectile projectile)) return;
        if (!(projectile.level() instanceof ServerLevel level)) return;

        Object hit = callNoArg(event, "getRayTraceResult");
        if (hit == null) hit = callNoArg(event, "getHitResult");

        Entity target = null;
        try {
            Object maybeEntity = callNoArg(hit, "getEntity");
            if (maybeEntity instanceof Entity ent) target = ent;
        } catch (Throwable ignored) {}

        String hitKind = "impact";
        try {
            Object type = callNoArg(hit, "getType");
            if (type != null) hitKind = "impact_" + String.valueOf(type).toLowerCase(java.util.Locale.ROOT);
        } catch (Throwable ignored) {}

        logProjectileHitIfNeeded(level, projectile, target, hitKind, 0.0f);
    }


    private static void logGuiOpenIfNeeded(ServerLevel level, ServerPlayer sp, PlayerContainerEvent.Open event) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_LOGGUIOPENIFNEEDED.enabled()) return;
        if (level == null || sp == null || event == null) return;
        if (!isEnabled(LoggerConfig.VALUES.logGuiOpen)) return;

        Object menu = callNoArg(event, "getContainer");
        try {
            if (menu != null && menu == sp.inventoryMenu) return; // do not log plain inventory screen
        } catch (Throwable ignored) {}

        String menuId = menuIdOf(menu);
        if (menuId == null || menuId.isBlank() || menuId.equals("minecraft:generic_9x3") || menuId.equals("minecraft:generic_9x6")) {
            // Generic chest-like menus are already covered by CONTAINER_OPEN when we know the block/entity.
            // Unknown menus are still useful, so only suppress obvious duplicate vanilla chest types.
            if (menuId != null && menuId.startsWith("minecraft:generic_")) return;
        }

        if (!shouldLogGeneric(sp, "GUI_OPEN:" + menuId, Math.max(250L, genericCooldownMs()))) return;

        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        e.type = ActionType.GUI_OPEN;
        e.actorUuid = CauseContext.actorUuid(sp);
        e.actorName = CauseContext.actorName(sp);
        e.x = sp.blockPosition().getX();
        e.y = sp.blockPosition().getY();
        e.z = sp.blockPosition().getZ();
        e.extra = "gui_open " + (menuId == null || menuId.isBlank() ? "unknown" : menuId);
        LoggerRuntime.storage(level).append(e);
    }

    private static String menuIdOf(Object menu) {
        if (menu == null) return "unknown";
        try {
            Object type = callNoArg(menu, "getType");
            if (type instanceof net.minecraft.world.inventory.MenuType<?> mt) {
                ResourceLocation id = BuiltInRegistries.MENU.getKey(mt);
                if (id != null) return id.toString();
            }
        } catch (Throwable ignored) {}
        try { return menu.getClass().getName(); } catch (Throwable ignored) { return "unknown"; }
    }

    private static boolean shouldLogUsePhaseItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        String itemId = itemIdOf(stack);
        String anim = useAnimName(stack);
        if (!"NONE".equals(anim)) return true;
        // Some modded weapons/items do not expose a vanilla use animation but are still important audit targets.
        return itemId.contains("bow")
                || itemId.contains("crossbow")
                || itemId.contains("trident")
                || itemId.contains("potion")
                || itemId.contains("wand")
                || itemId.contains("gun")
                || itemId.contains("rifle")
                || itemId.contains("staff");
    }

    private static String useAnimName(ItemStack stack) {
        try {
            Object anim = stack.getUseAnimation();
            return anim == null ? "NONE" : String.valueOf(anim).toUpperCase(java.util.Locale.ROOT);
        } catch (Throwable ignored) {
            return "NONE";
        }
    }

    private static void logItemUsePhase(ServerLevel level, ServerPlayer sp, ItemStack used, ActionType type, String phase) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_LOGITEMUSEPHASE.enabled()) return;
        if (level == null || sp == null || used == null || used.isEmpty() || type == null) return;
        String itemId = itemIdOf(used);
        String anim = useAnimName(used);
        String key = type.name() + ":" + itemId + ":" + phase;
        if (!shouldLogGeneric(sp, key, Math.max(150L, genericCooldownMs()))) return;

        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        e.type = type;
        e.actorUuid = CauseContext.actorUuid(sp);
        e.actorName = CauseContext.actorName(sp);
        e.x = sp.blockPosition().getX();
        e.y = sp.blockPosition().getY();
        e.z = sp.blockPosition().getZ();
        try { e.deferSnapshot(LogEntry.SnapshotField.ITEM, NbtSerde.snapshotItemStack(used.copy(), level.registryAccess())); } catch (Throwable ignored) {}
        e.count = Math.max(1, used.getCount());
        e.extra = phase + " " + itemId + " anim=" + anim;
        LoggerRuntime.storage(level).append(e);
    }

    private static void logProjectileShootIfNeeded(ServerLevel level, Projectile projectile) {
        if(projectile instanceof com.roften.avilixlogger.compat.industry.IndustrialChemicalProjectile)return;
        if (level == null || projectile == null || WeaponCombatAudit.traced(projectile)) return;
        if (!isEnabled(LoggerConfig.VALUES.logProjectileShots)) return;

        ActorInfo actor = projectileActor(level, projectile);
        if (actor == null || actor.uuid == null && CreateEntityOrigin.read(projectile) == null) return;

        long now = System.currentTimeMillis();
        String key = "PROJECTILE_SHOOT:" + projectile.getUUID();
        if (!shouldLogRecent(RECENT_GENERIC_ACTIONS, key, now, 250L)) return;

        String projectileType = entityTypeId(projectile);
        LogEntry e = new LogEntry();
        e.ts = now;
        e.dim = level.dimension().location().toString();
        e.type = ActionType.PROJECTILE_SHOOT;
        var origin = CreateEntityOrigin.read(projectile);
        if (origin != null) e.source = origin.source();
        e.actorUuid = actor.uuid;
        e.actorName = actor.name;
        e.x = projectile.blockPosition().getX();
        e.y = projectile.blockPosition().getY();
        e.z = projectile.blockPosition().getZ();
        EntityLogIdentity.capture(e, projectile);
        if (actor.player != null) {
            ItemStack src = bestHeldUseItem(actor.player, projectileType);
            if (src != null && !src.isEmpty()) {
                try { e.deferSnapshot(LogEntry.SnapshotField.ITEM, NbtSerde.snapshotItemStack(src.copy(), level.registryAccess())); } catch (Throwable ignored) {}
                e.count = Math.max(1, src.getCount());
                e.extra = "projectile_shoot " + projectileType + " source=" + itemIdOf(src);
            }
        }
        if (e.extra == null) e.extra = "projectile_shoot " + projectileType;
        LoggerRuntime.storage(level).append(e);
    }

    private static void logProjectileDamageHitIfNeeded(ServerLevel level, LivingDamageEvent.Pre event) {
        if (level == null || event == null) return;
        if (!isEnabled(LoggerConfig.VALUES.logProjectileHits)) return;
        try {
            Entity direct = event.getSource().getDirectEntity();
            if (direct instanceof Projectile projectile) {
                logProjectileHitIfNeeded(level, projectile, event.getEntity(), "entity_damage", event.getNewDamage());
            }
        } catch (Throwable ignored) {}
    }

    private static void logProjectileHitIfNeeded(ServerLevel level, Projectile projectile, Entity target, String hitKind, float damage) {
        if (level == null || projectile == null || WeaponCombatAudit.traced(projectile)) return;
        if (!isEnabled(LoggerConfig.VALUES.logProjectileHits)) return;

        boolean chemical=projectile instanceof com.roften.avilixlogger.compat.industry.IndustrialChemicalProjectile;
        ActorInfo actor = projectileActor(level, projectile);
        if(chemical&&actor==null)actor=new ActorInfo(null,"SYSTEM",null);
        if (actor == null || actor.uuid == null && CreateEntityOrigin.read(projectile) == null && !chemical) return;

        long now = System.currentTimeMillis();
        String key = "PROJECTILE_HIT:" + projectile.getUUID() + ":" + (target == null ? "block" : target.getUUID());
        if (!shouldLogRecent(RECENT_GENERIC_ACTIONS, key, now, 500L)) return;

        String projectileType = entityTypeId(projectile);
        LogEntry e = new LogEntry();
        e.ts = now;
        e.dim = level.dimension().location().toString();
        e.type = ActionType.PROJECTILE_HIT;
        var origin = CreateEntityOrigin.read(projectile);
        if (origin != null) e.source = origin.source();
        e.actorUuid = actor.uuid;
        e.actorName = actor.name;
        if (target != null) {
            e.x = target.blockPosition().getX();
            e.y = target.blockPosition().getY();
            e.z = target.blockPosition().getZ();
            EntityLogIdentity.capture(e, target);
        } else {
            e.x = projectile.blockPosition().getX();
            e.y = projectile.blockPosition().getY();
            e.z = projectile.blockPosition().getZ();
            EntityLogIdentity.capture(e, projectile);
        }
        String targetText = target == null ? "block" : entityTypeId(target);
        e.extra = "projectile_hit projectile=" + projectileType + " target=" + targetText
                + (hitKind == null || hitKind.isBlank() ? "" : " kind=" + hitKind)
                + (damage > 0.0f ? " damage=" + damage : "");
        if(chemical){e.source="mod:createdieselgenerators:chemical-projectile-contact";e.deferSnapshot(LogEntry.SnapshotField.BE_AFTER,com.roften.avilixlogger.compat.industry.IndustrialImpacts.projectile(projectile));}
        LoggerRuntime.storage(level).append(e);
    }

    private record ActorInfo(UUID uuid, String name, ServerPlayer player) {}

    private static ActorInfo projectileActor(ServerLevel level, Projectile projectile) {
        if (level == null || projectile == null) return null;
        var origin = CreateEntityOrigin.read(projectile);
        if (origin != null) return origin.actor()==null ? null : new ActorInfo(origin.actor(), origin.actorName(), null);
        try {
            Entity owner = projectile.getOwner();
            if (owner instanceof ServerPlayer sp && !(sp instanceof net.neoforged.neoforge.common.util.FakePlayer)) return new ActorInfo(sp.getUUID(), sp.getName().getString(), sp);
        } catch (Throwable ignored) {}
        return null;
    }

    private static String entityTypeId(Entity entity) {
        try {
            if (entity == null) return "unknown";
            ResourceLocation id = EntityType.getKey(entity.getType());
            return id == null ? "unknown" : id.toString();
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static ItemStack bestHeldUseItem(ServerPlayer sp, String projectileType) {
        if (sp == null) return ItemStack.EMPTY;
        try {
            ItemStack main = sp.getMainHandItem();
            ItemStack off = sp.getOffhandItem();
            if (looksLikeProjectileSource(main, projectileType)) return main;
            if (looksLikeProjectileSource(off, projectileType)) return off;
            if (main != null && !main.isEmpty()) return main;
            if (off != null && !off.isEmpty()) return off;
        } catch (Throwable ignored) {}
        return ItemStack.EMPTY;
    }

    private static boolean looksLikeProjectileSource(ItemStack stack, String projectileType) {
        if (stack == null || stack.isEmpty()) return false;
        String id = itemIdOf(stack);
        String p = projectileType == null ? "" : projectileType;
        if (id.contains("bow") || id.contains("crossbow") || id.contains("trident")) return true;
        if (id.contains("potion") && p.contains("potion")) return true;
        if (id.contains("snowball") && p.contains("snowball")) return true;
        if (id.contains("egg") && p.contains("egg")) return true;
        if (id.contains("ender_pearl") && p.contains("ender_pearl")) return true;
        return false;
    }

    private static String safeObjectString(Object value) {
        try { return value == null ? "" : String.valueOf(value); } catch (Throwable ignored) { return ""; }
    }


    private static boolean isEnabled(net.neoforged.neoforge.common.ModConfigSpec.BooleanValue value) {
        try {
            return LoggerConfig.isCaptureEnabled() && value != null && value.get();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static long genericCooldownMs() {
        try {
            return Math.max(0L, LoggerConfig.VALUES.genericActionCooldownMs.get());
        } catch (Throwable ignored) {
            return 500L;
        }
    }

    private static boolean shouldLogGeneric(ServerPlayer sp, String actionKey, long cooldownMs) {
        if (sp == null || actionKey == null) return false;
        if (cooldownMs <= 0L) return true;
        return shouldLogRecent(RECENT_GENERIC_ACTIONS, sp.getUUID() + ":" + actionKey, System.currentTimeMillis(), cooldownMs);
    }

    private static String itemIdOf(ItemStack stack) {
        try {
            if (stack == null || stack.isEmpty()) return "minecraft:air";
            ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
            return id == null ? "unknown" : id.toString();
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static void logItemUseIfNeeded(ServerLevel level, ServerPlayer sp, ItemStack used, BlockPos pos, String source) {
        if (level == null || sp == null || used == null || used.isEmpty()) return;
        if (!isEnabled(LoggerConfig.VALUES.logItemUse)) return;

        String itemId = itemIdOf(used);
        if (!shouldLogGeneric(sp, "ITEM_USE:" + itemId, genericCooldownMs())) return;

        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        e.type = ActionType.ITEM_USE;
        e.actorUuid = CauseContext.actorUuid(sp);
        e.actorName = CauseContext.actorName(sp);
        BlockPos p = pos == null ? sp.blockPosition() : pos;
        e.x = p.getX();
        e.y = p.getY();
        e.z = p.getZ();
        try { e.deferSnapshot(LogEntry.SnapshotField.ITEM, NbtSerde.snapshotItemStack(used.copy(), level.registryAccess())); } catch (Throwable ignored) {}
        e.count = Math.max(1, used.getCount());
        e.extra = "use item " + itemId + (source == null || source.isBlank() ? "" : " source=" + source);
        LoggerRuntime.storage(level).append(e);
    }

    private static void logBlockUseIfNeeded(ServerLevel level, Player player, BlockPos pos, BlockState state, ItemStack used, Direction face) {
        if (!CaptureHandlers.CORE_LOGGEREVENTHANDLERS_LOGBLOCKUSEIFNEEDED.enabled()) return;
        if (level == null || player == null || pos == null || state == null) return;
        if (!(player instanceof ServerPlayer sp)) return;
        if (!isEnabled(LoggerConfig.VALUES.logGenericBlockUse)) return;

        String blockId = "unknown";
        try {
            ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            if (id != null) blockId = id.toString();
        } catch (Throwable ignored) {}
        String key = "BLOCK_USE:" + pos.getX() + ":" + pos.getY() + ":" + pos.getZ() + ":" + blockId;
        if (!shouldLogGeneric(sp, key, genericCooldownMs())) return;

        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        e.type = ActionType.BLOCK_USE;
        e.actorUuid = CauseContext.actorUuid(sp);
        e.actorName = CauseContext.actorName(sp);
        e.x = pos.getX();
        e.y = pos.getY();
        e.z = pos.getZ();
        try { e.deferBlockAfter(state); } catch (Throwable ignored) {}
        if (used != null && !used.isEmpty()) {
            try { e.deferSnapshot(LogEntry.SnapshotField.ITEM, NbtSerde.snapshotItemStack(used.copy(), level.registryAccess())); } catch (Throwable ignored) {}
        }
        e.extra = "use block " + blockId + (face == null ? "" : " face=" + String.valueOf(face));
        LoggerRuntime.storage(level).append(e);
    }

    private static Object callNoArg(Object target, String method) {
        if (target == null || method == null) return null;
        try {
            Method m = target.getClass().getMethod(method);
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String safeResourceKeyString(Object value) {
        if (value == null) return "?";
        try {
            Method m = value.getClass().getMethod("location");
            Object loc = m.invoke(value);
            if (loc != null) return loc.toString();
        } catch (Throwable ignored) {}
        try { return String.valueOf(value); } catch (Throwable ignored) { return "?"; }
    }

    private static boolean isInventoryLike(ServerLevel level, BlockPos pos, BlockState state, BlockEntity be) {
        if (be instanceof Container) return true;
        return state.getMenuProvider(level, pos) != null;
    }

    private static boolean shouldTrackDelayedInteraction(BlockState state, BlockEntity be) {
        if (state == null) return false;
        if (be != null) return true;
        try {
            return state.hasAnalogOutputSignal()
                    || state.hasBlockEntity()
                    || !state.getFluidState().isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static BlockPos otherHalfChestPos(BlockPos pos, BlockState state) {
        if (!(state.getBlock() instanceof ChestBlock)) return null;
        if (!state.hasProperty(ChestBlock.TYPE) || !state.hasProperty(ChestBlock.FACING)) return null;
        ChestType type = state.getValue(ChestBlock.TYPE);
        if (type == ChestType.SINGLE) return null;
        Direction facing = state.getValue(ChestBlock.FACING);
        // In vanilla: the second half is offset by a perpendicular direction depending on left/right.
        return pos.relative(type == ChestType.LEFT ? facing.getClockWise() : facing.getCounterClockWise());
    }

    private static void inspectAndSend(ServerLevel level, ServerPlayer player, BlockPos pos, BlockState state) {
        LogQuery q = new LogQuery();
        q.dim = level.dimension().location().toString();
        q.sinceTs = System.currentTimeMillis() - 7L * 24L * 60L * 60_000L; // last 7 days

        // Double chest: instead of merging two queries, query the minimal AABB that covers both halves.
        BlockPos other = otherHalfChestPos(pos, state);
        if (other != null) {
            int minX = Math.min(pos.getX(), other.getX());
            int maxX = Math.max(pos.getX(), other.getX());
            int minY = Math.min(pos.getY(), other.getY());
            int maxY = Math.max(pos.getY(), other.getY());
            int minZ = Math.min(pos.getZ(), other.getZ());
            int maxZ = Math.max(pos.getZ(), other.getZ());
            q.minPos = new BlockPos(minX, minY, minZ);
            q.maxPos = new BlockPos(maxX, maxY, maxZ);
        } else {
            q.exactPos = pos;
        }

        String blockId = String.valueOf(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
        String title = "Inspect " + blockId + " @ " + pos.getX() + " " + pos.getY() + " " + pos.getZ();
        LastQueryManager.State st = LastQueryManager.set(player, q, title);
        ChatLogPager.renderAndSend(level, player, st);
    }

    private static java.util.UUID getItemEntityThrowerUuid(ItemEntity ent) {
        try {
            var m = ent.getClass().getMethod("getThrower");
            Object r = m.invoke(ent);
            if (r instanceof java.util.UUID u) return u;
        } catch (Throwable ignored) {
        }
        return null;
    }


    private static ActorTracker.ActorRef resolveActorForEntity(ServerLevel level, Entity ent, CompoundTag entityTag) {
        // The current synchronous action is the only generic proof. Neither persisted owner
        // tags nor the last person who mounted/placed/attacked an entity prove who removed it.
        CauseContext.Cause cause = CauseContext.peek();
        if (cause == null || cause.actorUuid() == null) {
            var origin = CreateEntityOrigin.read(ent);
            return origin != null && origin.actor() != null ? new ActorTracker.ActorRef(System.currentTimeMillis(), origin.actor(), origin.actorName()) : null;
        }
        return cause != null && cause.actorUuid() != null
                ? new ActorTracker.ActorRef(System.currentTimeMillis(), cause.actorUuid(), cause.actorName()) : null;
    }

    private static int getPickupDelayCompat(ItemEntity ent) { return ent != null && ent.hasPickUpDelay() ? 1 : 0; }
    private static int getEntityAgeTicksCompat(Entity ent) { return ent == null ? -1 : ent.tickCount; }

    @SubscribeEvent
    public void onEntityLeave(EntityLeaveLevelEvent event) {
        if (!CaptureHandlers.ENTITY_LEAVE.enabled() || !CaptureTypePolicy.enabled(3)
                || CaptureTypePolicy.suppressed()) return;
        if (!LoggerConfig.isCaptureEnabled()) return;
        if (!(event.getLevel() instanceof ServerLevel level)) return;

        Entity ent = event.getEntity();
        if (ent == null) return;
        if (com.roften.avilixlogger.compat.corpse.CorpseLifecycleAudit.handles(ent)) return;
        if(CreateSupport.available()&&(com.roften.avilixlogger.compat.create.CartAutomationAudit.worldCovered(ent)||com.roften.avilixlogger.compat.create.CreateLifecycleAudit.handles(ent)))return;
        var origin=CreateEntityOrigin.read(ent);
        if(!LoggerConfig.VALUES.logEntities.get() && origin==null
                && CreateContraptionKind.id(MutationSourceResolver.resolveExternalSource())==null)return;
        if (ent instanceof Player) return;
        if (CartAuditContext.restoring()) return;
        if (ent instanceof com.roften.avilixlogger.compat.create.CartEntityAccess a && a.avilixlogger$mountedState() != null) return;
        if (ent instanceof AbstractMinecart && ent.getPersistentData().contains("AvilixCartAudit")) return;

        if (ent instanceof Projectile || ent instanceof ExperienceOrb) return;
        if (ent instanceof ItemEntity item && (origin==null
                || com.roften.avilixlogger.compat.create.CartLootTransferAudit.capturing(item))) return;

        // Отфильтровываем выгрузку чанка/переход измерений и т.п. — логируем только реальные удаления.
        Entity.RemovalReason removalReason;
        try {
            Entity.RemovalReason rr = ent.getRemovalReason();
            if (rr != Entity.RemovalReason.KILLED && rr != Entity.RemovalReason.DISCARDED) return;
            removalReason = rr;
        } catch (Throwable ignored) {
            // Если API изменилось, лучше не шуметь в логах.
            return;
        }

        // LivingDeathEvent owns normal deaths. DISCARDED living entities are only interesting when
        // a player or an external mod caused them; natural despawns must not flood the database.
        if (ent instanceof net.minecraft.world.entity.LivingEntity && removalReason == Entity.RemovalReason.KILLED) return;
        CauseContext.Cause cause = CauseContext.peek();
        String mutationSource = MutationSourceResolver.resolveExternalSource();
        if(cause!=null && CreateContraptionKind.id(mutationSource)==null)mutationSource=null;
        if (mutationSource == null && cause == null) mutationSource = MutationSourceResolver.sourceFor(ent);
        boolean miscEntity = ent instanceof AbstractMinecart || ent.getType().getCategory() == MobCategory.MISC;
        if (!miscEntity && cause == null && mutationSource == null) return;

        boolean isPlane = false;
        try { isPlane = AirplanesCompatHooks.isPlaneEntity(ent); } catch (Throwable ignored) {}

        LogEntry e = new LogEntry();
        e.ts = System.currentTimeMillis();
        e.dim = level.dimension().location().toString();
        // AirPlanesLogger parity: plane removal is its own type.
        e.type = isPlane ? ActionType.PLANE_REMOVE : ActionType.ENTITY_DEATH;
        e.actorUuid = null;
        e.actorName = null;
        e.x = ent.blockPosition().getX();
        e.y = ent.blockPosition().getY();
        e.z = ent.blockPosition().getZ();
        EntityLogIdentity.capture(e, ent);
        CompoundTag preRemoveSnapshot = null;
        try {
            if (CreateContraptionSnapshotStore.isCreateContraptionEntity(ent)) {
                preRemoveSnapshot = CreateContraptionSnapshotStore.takeFreshTag(ent.getUUID(), e.dim, 30_000L);
            }
        } catch (Throwable ignored) {}
        CompoundTag entityTag = preRemoveSnapshot != null ? preRemoveSnapshot : NbtSerde.snapshotEntity(level, ent);
        e.deferSnapshot(LogEntry.SnapshotField.ENTITY, entityTag);
        if(ent instanceof ItemEntity item) {
            e.deferSnapshot(LogEntry.SnapshotField.ITEM,NbtSerde.snapshotItemStack(item.getItem(),level.registryAccess()));
            e.count=item.getItem().getCount();
            e.extra="construction drop removed; reason="+removalReason.name().toLowerCase(java.util.Locale.ROOT);
        }
        e.source = mutationSource != null ? mutationSource
                : (cause != null ? "player:" + cause.kind().name().toLowerCase(java.util.Locale.ROOT) : null);
        if (cause != null && cause.actorUuid() != null) {
            e.actorUuid = cause.actorUuid();
            e.actorName = cause.actorName();
        }

        ActorTracker.ActorRef ar = resolveActorForEntity(level, ent, entityTag);
        if (ar != null) {
            e.actorUuid = ar.actorUuid();
            e.actorName = ar.actorName();
        }

        if (isPlane) {
            // Store owner + cause in extra for offline filtering.
            String ownerName = null;
            String ownerUuid = null;
            try {
                var tag = entityTag;
                ownerName = com.roften.avilixlogger.compat.airplanes.AirplanesCompatHooks.ownerNameFromTag(tag);
                ownerUuid = com.roften.avilixlogger.compat.airplanes.AirplanesCompatHooks.ownerUuidFromTag(tag);
            } catch (Throwable ignored) {}
            String removalCause = null;
            try { removalCause = CauseTracker.pop(ent.getUUID()); } catch (Throwable ignored) {}
            String safeName = (ownerName == null ? "" : ownerName.replace("\"", "\\\""));
            String safeUuid = (ownerUuid == null ? "" : ownerUuid);
            String safeCause = (removalCause == null ? "" : removalCause.replace("\"", "\\\""));
            e.extra = "{\"kind\":\"plane_remove\",\"ownerName\":\"" + safeName + "\",\"ownerUuid\":\"" + safeUuid + "\",\"cause\":\"" + safeCause + "\"}";
        } else if(e.extra==null) {
            e.extra = "remove " + e.entityType;
        }
        LoggerRuntime.storage(level).append(e);
    }


}
