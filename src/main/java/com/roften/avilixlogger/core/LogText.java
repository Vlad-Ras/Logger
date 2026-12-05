package com.roften.avilixlogger.core;

import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.regex.Pattern;

/**
 * Formatting utilities for log entries.
 *
 * Requirements:
 * - Block subject must display only block name (not full BlockState SNBT).
 * - Item actions must display item name and count.
 * - Coordinates must be clickable and allow teleporting.
 */
public final class LogText {
    private LogText() {}

    private static final ZoneId ZONE = ZoneId.systemDefault();
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss");

    private static final Pattern SNBT_NAME_QUOTED = Pattern.compile("Name\\s*:\\s*\\\"([^\\\"]+)\\\"");
    private static final Pattern SNBT_NAME_BARE = Pattern.compile("Name\\s*:\\s*([a-z0-9_\\-\\.]+:[a-z0-9_\\-\\.]+)");
    private static final Pattern ITEM_ID_QUOTED = Pattern.compile("id\\s*:\\s*\\\"([^\\\"]+)\\\"");
    private static final Pattern ITEM_ID_BARE = Pattern.compile("id\\s*:\\s*([a-z0-9_\\-\\.]+:[a-z0-9_\\-\\.]+)");

    /** Backward-compatible: renders without registry-based translations. */
    public static Component toChatLine(LogEntry e) {
        return toChatLine(null, e);
    }

    public static MutableComponent timePrefix(long timestamp) {
        String time = TIME_FMT.format(Instant.ofEpochMilli(timestamp).atZone(ZONE));
        return Component.empty().append(Component.literal("[" + time + "] ").withStyle(ChatFormatting.DARK_GRAY));
    }

    public static Component toChatLine(ServerLevel level, LogEntry e) {
        if (e == null) return Component.empty();

        MutableComponent c = timePrefix(e.ts);

        // New player-death rows persist the exact vanilla/modded death text produced by the combat
        // tracker. Render that text directly instead of rebuilding it from killer/victim fields.
        if ((e.type == ActionType.PLAYER_DEATH || e.type == ActionType.PLAYER_KILL) && DeathLogDetails.message(e) != null) {
            String deathMessage = DeathLogDetails.message(e);
            if (!deathMessage.isBlank()) {
                c.append(DeathLogDetails.messageComponent(e).copy().withStyle(ChatFormatting.DARK_RED));
                c.append(Component.literal(" (").withStyle(ChatFormatting.DARK_GRAY));
                c.append(coordComponent(e));
                c.append(Component.literal(")").withStyle(ChatFormatting.DARK_GRAY));
                return c;
            }
        }

        // Actor attribution is not always possible for server-side actions (worldgen, automation, async spawns).
        // In such cases, show a neutral "server" actor instead of "?" to reduce noise without blaming players.
        boolean hasActor = e.actorName != null && !e.actorName.isBlank();
        String who = e.type == ActionType.CREATE_DEPLOYER_ACTION ? "Активатор" + (hasActor ? " (владелец: " + e.actorName + ")" : "") : hasActor ? e.actorName : "Сервер";

        MutableComponent whoComp = Component.literal(who)
                .withStyle(hasActor ? ChatFormatting.AQUA : ChatFormatting.DARK_GRAY);

        if (e.actorUuid != null && hasActor) {
            whoComp = whoComp.withStyle(s -> s.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                    Component.literal("UUID: " + e.actorUuid).withStyle(ChatFormatting.GRAY))));
            // удобнее быстро подставлять ник в команду
            whoComp = whoComp.withStyle(s -> s.withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, "/log lookup 10m " + (hasActor ? e.actorName : who))));
        }
        c.append(whoComp);
        c.append(Component.literal(" "));

        // Action label
        String action = BlockChangeDetails.isStateOnlyPlacement(e) ? "изменил состояние" : actionLabel(e.type);
        String auditSummary=ModAuditDetails.feedSummary(e);
        if(e.type==ActionType.CLAIM_ACTION) {
            if(auditSummary.startsWith("расприватил"))action="расприватил чанк";
            else if(auditSummary.startsWith("заприватил"))action="заприватил чанк";
        }
        c.append(Component.literal(action).withStyle(actionColor(e.type)));
        c.append(Component.literal(" "));

        // Subject
        MutableComponent subj = subjectComponent(level, e);
        if (subj != null) {
            c.append(subj.withStyle(subjectColor(e.type)));
            // Count directly in the main line for item actions
            if (isItemType(e.type) && e.count > 0) {
                var me = Ae2TransferDetails.summary(e);
                c.append(Component.literal(" x" + (me == null ? e.count : me.amount())).withStyle(ChatFormatting.GRAY));
            }

            // For container put/take, show where the change happened.
            if (level != null && (e.type == ActionType.CONTAINER_PUT || e.type == ActionType.CONTAINER_TAKE)) {
                MutableComponent where = blockNameComponent(level, e.blockAfter);
                if (where != null) {
                    c.append(Component.literal(" ").withStyle(ChatFormatting.GRAY));
                    c.append(Component.literal(e.type == ActionType.CONTAINER_PUT ? "в " : "из ").withStyle(ChatFormatting.GRAY));
                    c.append(where.withStyle(ChatFormatting.YELLOW));
                }
            }
            if((e.type==ActionType.CONTAINER_PUT||e.type==ActionType.CONTAINER_TAKE)&&e.entityUuid!=null){
                c.append(Component.literal(e.type==ActionType.CONTAINER_PUT?" в ":" из ")).append(EntityLogIdentity.label(e));
            }
            c.append(Component.literal(" "));
        }

        if(e.type==ActionType.WEAPON_KILL){
            var weapon=WeaponCombatTrace.weaponLabel(e);
            if(weapon!=null)c.append(Component.literal("из ")).append(weapon).append(Component.literal(" "));
        }

        // Coordinates (clickable tp)
        c.append(Component.literal("(").withStyle(ChatFormatting.DARK_GRAY));
        c.append(coordComponent(e));
        c.append(Component.literal(")").withStyle(ChatFormatting.DARK_GRAY));

        if(!auditSummary.isEmpty())c.append(Component.literal(" · "+auditSummary).withStyle(ChatFormatting.GRAY));

        var blockChanges=BlockChangeDetails.changes(e);
        if(!blockChanges.isEmpty()){
            String summary=String.join("; ",blockChanges.subList(0,Math.min(2,blockChanges.size())));
            if(summary.length()>260)summary=summary.substring(0,260)+"…";
            c.append(Component.literal(" · "+summary).withStyle(ChatFormatting.GRAY));
        }

        // For container snapshot entries, append a short + / - summary directly in the main line.
        try {
            if (level != null
                    && e.type == ActionType.BLOCK_ENTITY_NBT_CHANGE
                    && e.extra != null && e.extra.startsWith("container change")
                    && e.containerSlotsBefore != null && e.containerSlotsAfter != null
                    && !e.containerSlotsBefore.isBlank() && !e.containerSlotsAfter.isBlank()) {
                var agg = ContainerSlotDiffUtil.diffAggregated(e.containerSlotsBefore, e.containerSlotsAfter, level.registryAccess());
                if (agg != null && !agg.isEmpty()) {
                    java.util.List<Component> plus = new java.util.ArrayList<>();
                    java.util.List<Component> minus = new java.util.ArrayList<>();
                    for (var ent : agg.entrySet()) {
                        int delta = ent.getValue();
                        if (delta == 0) continue;
                        var label = Component.literal((delta > 0 ? "+" : "") + delta + " ")
                                .append(itemNameComponent(level, ent.getKey()));
                        if (delta > 0) plus.add(label.withStyle(ChatFormatting.GREEN));
                        else minus.add(label.withStyle(ChatFormatting.RED));
                    }
                    int maxEach = 3;
                    if (!plus.isEmpty() || !minus.isEmpty()) {
                        c.append(Component.literal(" ").withStyle(ChatFormatting.DARK_GRAY));
                        int shown = 0;
                        for (int i = 0; i < plus.size() && i < maxEach; i++) {
                            if (shown++ > 0) c.append(Component.literal(", ").withStyle(ChatFormatting.DARK_GRAY));
                            c.append(plus.get(i));
                        }
                        for (int i = 0; i < minus.size() && i < maxEach; i++) {
                            if (shown++ > 0) c.append(Component.literal(", ").withStyle(ChatFormatting.DARK_GRAY));
                            c.append(minus.get(i));
                        }
                        int rest = Math.max(0, (plus.size() - maxEach)) + Math.max(0, (minus.size() - maxEach));
                        if (rest > 0) {
                            c.append(Component.literal(" …" + rest).withStyle(ChatFormatting.DARK_GRAY));
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        // Optional attribution hint (e.g. Create devices)
        if (e.source != null && !e.source.isBlank()) {
            c.append(Component.literal(" ").withStyle(ChatFormatting.GRAY));
            c.append(Component.literal("[via " + e.source + "]").withStyle(ChatFormatting.DARK_GRAY));
        }
        return c;
    }

    private static boolean isItemType(ActionType t) {
        return t == ActionType.CONTAINER_PUT
                || t == ActionType.CONTAINER_TAKE
                || t == ActionType.ITEM_PICKUP
                || t == ActionType.ITEM_DROP
                || t == ActionType.ITEM_CRAFT
                || t == ActionType.ITEM_GIFT || t == ActionType.ITEM_TRADE
                || t == ActionType.ITEM_TRANSFORM
                || t == ActionType.ITEM_SMELT
                || t == ActionType.ITEM_USE
                || t == ActionType.ITEM_USE_START
                || t == ActionType.ITEM_USE_STOP
                || t == ActionType.ITEM_CONSUME
                || t == ActionType.ME_PUT
                || t == ActionType.ME_TAKE
                || t == ActionType.BACKPACK_PUT || t == ActionType.BACKPACK_TAKE;
    }

    private static ChatFormatting actionColor(ActionType t) {
        if (t == null) return ChatFormatting.GRAY;
        return switch (t) {
            case BLOCK_BREAK -> ChatFormatting.RED;
            case BLOCK_PLACE -> ChatFormatting.GREEN;
            case BLOCK_INTERACT, BLOCK_USE, CONTAINER_OPEN -> ChatFormatting.GOLD;
            case BLOCK_ENTITY_NBT_CHANGE -> ChatFormatting.YELLOW;

            case CONTAINER_PUT, ITEM_PICKUP, ITEM_CRAFT, ITEM_TRANSFORM, ITEM_GIFT, ITEM_TRADE, ITEM_SMELT, ITEM_CONSUME, ITEM_USE_START, PROJECTILE_SHOOT -> ChatFormatting.GREEN;
            case CONTAINER_TAKE, ITEM_DROP, ITEM_USE_STOP -> ChatFormatting.RED;
            case ME_PUT, BACKPACK_PUT -> ChatFormatting.GREEN;
            case ME_TAKE, BACKPACK_TAKE, BACKPACK_DESTROY -> ChatFormatting.RED;
            case ME_UPGRADE_CHANGE, ME_FILTER_CHANGE, ME_SETTING_CHANGE, ME_CELL_CHANGE, ME_CRAFT_REQUEST, ME_CRAFT_CANCEL, ME_CRAFT_FINISH -> ChatFormatting.YELLOW;

            case PLAYER_JOIN, PLAYER_RESPAWN, PLAYER_DIMENSION_CHANGE, GUI_OPEN -> ChatFormatting.GREEN;
            case PLAYER_LEAVE -> ChatFormatting.RED;
            case PLAYER_DEATH, ENTITY_DEATH -> ChatFormatting.DARK_RED;

            case ENTITY_SPAWN -> ChatFormatting.LIGHT_PURPLE;
            case ENTITY_INTERACT, ENTITY_ATTACK, PROJECTILE_HIT -> ChatFormatting.GOLD;
            case ENTITY_OWNER_SET, ENTITY_EQUIPMENT_CHANGE, CORPSE_CONTENT_CHANGE, CLAIM_ACTION, PARTY_CHANGE, PROTECTION_CHANGE, MACHINE_STATE_CHANGE, MACHINE_CONTENT_CHANGE, EXPERIENCE_CHANGE -> ChatFormatting.YELLOW;
            case CHAT_MESSAGE -> ChatFormatting.AQUA;

            case CART_ASSEMBLE,CART_PLACE,CART_LOAD -> ChatFormatting.GREEN;
            case CART_DISASSEMBLE,CART_PACK,CART_REMOVE,CART_UNLOAD -> ChatFormatting.RED;
            case CART_STATUS,CART_TRANSFER,CREATE_DEPLOYER_ACTION -> ChatFormatting.GOLD;
            case CART_CONTENT_CHANGE,CART_STRUCTURE_CHANGE -> ChatFormatting.YELLOW;
            case CART_MOVE,CART_ROLLBACK -> ChatFormatting.AQUA;
            case TRAIN_ASSEMBLE -> ChatFormatting.GREEN;
            case TRAIN_DISASSEMBLE -> ChatFormatting.RED;
            case TRAIN_SCHEDULE_TAKE -> ChatFormatting.GOLD;
            case TRAIN_CONTROL_START -> ChatFormatting.AQUA;
            case TRAIN_CONTROL_STOP -> ChatFormatting.GRAY;
            case TRAIN_SCHEDULE_PUT -> ChatFormatting.GOLD;

            default -> ChatFormatting.GRAY;
        };
    }

    private static ChatFormatting subjectColor(ActionType t) {
        if (t == null) return ChatFormatting.WHITE;
        return switch (t) {
            case ENTITY_DEATH, ENTITY_SPAWN -> ChatFormatting.LIGHT_PURPLE;
            default -> ChatFormatting.WHITE;
        };
    }

    public static String actionLabel(ActionType t) {
        if (t == null) return "сделал";
        return switch (t) {
            case BLOCK_BREAK -> "сломал";
            case BLOCK_PLACE -> "поставил";
            case BLOCK_INTERACT -> "изменил через использование";
            case BLOCK_USE -> "использовал";
            case BLOCK_ENTITY_NBT_CHANGE -> "изменил";
            case CONTAINER_OPEN -> "открыл";

            case CONTAINER_PUT -> "положил";
            case CONTAINER_TAKE -> "достал";
            case ME_PUT -> "положил в МЭ";
            case ME_TAKE -> "забрал из МЭ";
            case ME_UPGRADE_CHANGE -> "изменил улучшение МЭ";
            case ME_FILTER_CHANGE -> "изменил фильтр МЭ";
            case ME_SETTING_CHANGE -> "изменил настройку МЭ";
            case ME_CRAFT_REQUEST -> "отправил заказ МЭ";
            case ME_CRAFT_CANCEL -> "отменил заказ МЭ";
            case ME_CRAFT_FINISH -> "завершил задание МЭ";
            case ME_CELL_CHANGE -> "изменил ячейку МЭ";
                        case BACKPACK_CREATE -> "создал рюкзак";
            case BACKPACK_DISCOVER -> "учёл рюкзак";
            case BACKPACK_EQUIP -> "надел рюкзак";
            case BACKPACK_UNEQUIP -> "снял рюкзак";
            case BACKPACK_OPEN -> "открыл рюкзак";
            case BACKPACK_CLOSE -> "закрыл рюкзак";
            case BACKPACK_PUT -> "положил в рюкзак";
            case BACKPACK_TAKE -> "достал из рюкзака";
            case BACKPACK_CONTENT_CHANGE -> "изменил содержимое рюкзака";
            case BACKPACK_PLACE -> "поставил рюкзак";
            case BACKPACK_REMOVE -> "снял рюкзак с подставки";
            case BACKPACK_DROP -> "выбросил рюкзак";
            case BACKPACK_PICKUP -> "подобрал рюкзак";
            case BACKPACK_DESTROY -> "уничтожен рюкзак";
            case BACKPACK_LOAD -> "загрузил рюкзак";
            case BACKPACK_UNLOAD -> "выгрузил рюкзак";
            case BACKPACK_TRANSFER -> "переместил рюкзак";
            case BACKPACK_UPGRADE_CHANGE -> "изменил улучшения или настройки рюкзака";
            case BACKPACK_UPGRADE_USE -> "сработало улучшение рюкзака";
            case BACKPACK_STATE -> "изменил состояние рюкзака";
            case BACKPACK_RECOVER -> "восстановил рюкзак";
            case BACKPACK_RETURN -> "вернул рюкзак";
            case CART_ASSEMBLE -> "собрал конструкцию";
            case CART_DISASSEMBLE -> "разобрал конструкцию";
            case CART_PACK -> "упаковал конструкцию в предмет";
            case CART_PLACE -> "установил упакованную конструкцию";
            case CART_REMOVE -> "удалил конструкцию";
            case CART_LOAD -> "загрузил конструкцию";
            case CART_UNLOAD -> "выгрузил конструкцию";
            case CART_MOVE -> "переместил конструкцию";
            case CART_STATUS -> "изменил статус конструкции";
            case CREATE_DEPLOYER_ACTION -> "выполнил действие:";
            case CART_CONTENT_CHANGE -> "изменил груз конструкции";
            case CART_STRUCTURE_CHANGE -> "изменил блок конструкции";
            case CART_TRANSFER -> "передал ресурс конструкции";
            case CART_ROLLBACK -> "откатил конструкцию";

            case ITEM_PICKUP -> "подобрал";
            case ITEM_DROP -> "выбросил";
            case ITEM_CRAFT -> "скрафтил";
            case WEAPON_RELOAD -> "перезарядка / боезапас";
            case WEAPON_KILL -> "убил";
            case ITEM_GIFT -> "выдача подарка";
            case ITEM_TRADE -> "обменял у торговца";
            case ITEM_TRANSFORM -> "преобразовал предметы";
            case ITEM_SMELT -> "переплавил";
            case ITEM_USE -> "использовал";
            case ITEM_USE_START -> "начал использовать";
            case ITEM_USE_STOP -> "отпустил/прервал";
            case ITEM_CONSUME -> "съел/выпил";
            case PROJECTILE_SHOOT -> "выстрелил";
            case PROJECTILE_HIT -> "попал";

            case ENTITY_DEATH -> "убил";
            case ENTITY_SPAWN -> "заспавнил";
            case ENTITY_MOUNT -> "сел";
            case ENTITY_DISMOUNT -> "вышел";
            case ENTITY_CONTAINER_OPEN -> "открыл";
            case ENTITY_INTERACT -> "взаимодействовал с";
            case ENTITY_ATTACK -> "ударил";
            case ENTITY_OWNER_SET -> "сменил владельца";

            case PLANE_PLACE -> "поставил самолёт";
            case PLANE_REMOVE -> "убрал самолёт";
            case PLANE_MOUNT -> "сел в самолёт";
            case PLANE_PICKUP -> "подобрал самолёт";

            case PLAYER_DEATH -> "умер";
            case PLAYER_JOIN -> "вошёл";
            case PLAYER_LEAVE -> "вышел";
            case PLAYER_DIMENSION_CHANGE -> "сменил измерение";
            case PLAYER_RESPAWN -> "возродился";
            case GUI_OPEN -> "открыл интерфейс";
            case GUI_CHANGE -> "изменил настройки интерфейса";
            case ENTITY_EQUIPMENT_CHANGE -> "изменилось снаряжение";
            case CORPSE_CONTENT_CHANGE -> "изменил содержимое тела";
            case CLAIM_ACTION -> "действие с территорией";
            case PARTY_CHANGE -> "изменил команду или её настройки";
            case PROTECTION_CHANGE -> "изменил настройки защиты";
            case MACHINE_STATE_CHANGE -> "изменил состояние механизма";
            case MACHINE_CONTENT_CHANGE -> "изменил содержимое механизма";
            case EXPERIENCE_CHANGE -> "изменил опыт и снаряжение";
            case CAPTURE_GAP -> "пропуск захвата Logger";
            case LOGGER_DIAGNOSTIC -> "проверка записи Logger";
            case CHAT_MESSAGE -> "написал";

            case TRAIN_ASSEMBLE -> "собрал поезд";
            case TRAIN_DISASSEMBLE -> "разобрал поезд";
            case TRAIN_SCHEDULE_TAKE -> "забрал расписание";
            case TRAIN_CONTROL_START -> "начал управление";
            case TRAIN_CONTROL_STOP -> "закончил управление";
            case TRAIN_SCHEDULE_PUT -> "поставил расписание";

            default -> "сделал";
        };
    }


    private static MutableComponent subjectComponent(ServerLevel level, LogEntry e) {
        if (e == null || e.type == null) return null;

        return switch (e.type) {
            case ENTITY_EQUIPMENT_CHANGE, CORPSE_CONTENT_CHANGE -> EntityLogIdentity.label(e);
            case EXPERIENCE_CHANGE -> e.blockAfter==null?EntityLogIdentity.label(e):blockNameComponent(level,e.blockAfter);
            case MACHINE_STATE_CHANGE, MACHINE_CONTENT_CHANGE -> blockNameComponent(level, e.blockAfter);
            case CLAIM_ACTION -> Component.literal("территория OPAC");
            case PARTY_CHANGE -> Component.literal("команда и её настройки");
            case PROTECTION_CHANGE -> Component.literal("настройки защиты");

            // blocks
            case BLOCK_BREAK -> blockNameComponent(level, e.blockBefore);
            case BLOCK_PLACE, BLOCK_INTERACT, BLOCK_USE, CONTAINER_OPEN, BLOCK_ENTITY_NBT_CHANGE -> blockNameComponent(level, e.blockAfter);

            // container/item diffs
            case CONTAINER_PUT, CONTAINER_TAKE, ITEM_PICKUP, ITEM_DROP, ITEM_CRAFT, WEAPON_RELOAD, ITEM_TRANSFORM, ITEM_GIFT, ITEM_TRADE, ITEM_SMELT, ITEM_USE, ITEM_USE_START, ITEM_USE_STOP, ITEM_CONSUME, PLANE_PICKUP ->
                    itemNameComponent(level, e.itemStackNbt);
            case ME_CRAFT_REQUEST, ME_CRAFT_CANCEL, ME_CRAFT_FINISH -> {
                var job = Ae2CraftingDetails.summary(e);
                yield Component.literal(job == null ? "заказ МЭ" : job.label());
            }
            case ME_PUT, ME_TAKE -> {
                var me = Ae2TransferDetails.summary(e);
                if (me != null && !me.kind().equals("i")) yield Component.literal(me.label());
                MutableComponent item = itemNameComponent(level, e.itemStackNbt);
                yield item != null ? item : Component.literal(e.extra != null ? e.extra : "ресурс МЭ");
            }
            case ME_UPGRADE_CHANGE, ME_FILTER_CHANGE, ME_SETTING_CHANGE, ME_CELL_CHANGE -> {
                var setting = Ae2ConfigurationDetails.label(e);
                yield Component.literal(setting != null ? setting : e.extra != null ? e.extra : "устройство МЭ");
            }

            case BACKPACK_PUT,BACKPACK_TAKE -> {
                MutableComponent item=itemNameComponent(level,e.itemStackNbt);
                yield Component.literal(backpackLabel(e)).append(" · ").append(item==null?Component.literal("предмет"):item);
            }
            case BACKPACK_CREATE,BACKPACK_DISCOVER,BACKPACK_EQUIP,BACKPACK_UNEQUIP,BACKPACK_OPEN,BACKPACK_CLOSE,BACKPACK_CONTENT_CHANGE,BACKPACK_PLACE,BACKPACK_REMOVE,BACKPACK_DROP,BACKPACK_PICKUP,BACKPACK_DESTROY,BACKPACK_LOAD,BACKPACK_UNLOAD,BACKPACK_TRANSFER,BACKPACK_UPGRADE_CHANGE,BACKPACK_UPGRADE_USE,BACKPACK_STATE,BACKPACK_RECOVER,BACKPACK_RETURN -> Component.literal(backpackLabel(e));

            case CREATE_DEPLOYER_ACTION -> Component.literal(CreateDeployerDetails.resultLabel(e));
            case CART_STRUCTURE_CHANGE -> {
                var tag=e.beAfter==null||e.beAfter.length()>1_048_576?null:NbtSerde.fromSnbt(e.beAfter);
                var state=tag==null?null:tag.getCompound("State");
                var block=state==null||state.isEmpty()?null:blockNameComponent(level,state.toString());
                var label=Component.literal(java.util.Objects.toString(CreateContraptionKind.id(e.source),"конструкция Create"));
                yield block==null?label:label.append(" · ").append(block);
            }
            case CART_ASSEMBLE,CART_DISASSEMBLE,CART_PACK,CART_PLACE,CART_REMOVE,CART_LOAD,CART_UNLOAD,CART_MOVE,CART_STATUS,CART_CONTENT_CHANGE,CART_TRANSFER,CART_ROLLBACK ->
                    Component.literal(java.util.Objects.toString(CreateContraptionKind.id(e.source),"конструкция Create"));
            // schedule: и забрал, и поставил показываем предметом
            case TRAIN_SCHEDULE_TAKE, TRAIN_SCHEDULE_PUT ->
                    itemNameComponent(level, e.itemStackNbt);

            // trains: показываем имя поезда из extra.trainName
            case TRAIN_ASSEMBLE, TRAIN_DISASSEMBLE, TRAIN_CONTROL_START, TRAIN_CONTROL_STOP -> {
                String tn = null;
                try { tn = extractJsonString(e.extra, "trainName"); } catch (Throwable ignored) {}
                if (tn == null || tn.isBlank()) tn = "поезд";
                yield Component.literal(tn);
            }

            case PROJECTILE_SHOOT -> {
                MutableComponent src = itemNameComponent(level, e.itemStackNbt);
                yield src != null ? src : Component.literal(e.entityType != null ? e.entityType : "projectile");
            }
            case PROJECTILE_HIT, WEAPON_KILL -> EntityLogIdentity.label(e);

            // entities / planes / etc (оставь как у тебя было — ниже максимально безопасный вариант)
            case ENTITY_DEATH, ENTITY_SPAWN, ENTITY_MOUNT, ENTITY_DISMOUNT, ENTITY_CONTAINER_OPEN, ENTITY_INTERACT, ENTITY_ATTACK,
                 PLANE_PLACE, PLANE_REMOVE, PLANE_MOUNT, ENTITY_OWNER_SET -> {
                // если у тебя уже есть логика для самолётов/энтити — можно вернуть её обратно.
                yield EntityLogIdentity.label(e);
            }

            // player events / chat / gui
            case GUI_CHANGE -> Component.literal(e.extra == null ? "интерфейс" : e.extra);
            case GUI_OPEN -> Component.literal(e.extra != null ? e.extra.replaceFirst("^gui_open\\s+", "") : "интерфейс");
            case PLAYER_DEATH, PLAYER_JOIN, PLAYER_LEAVE, PLAYER_DIMENSION_CHANGE, PLAYER_RESPAWN -> null;
            case CHAT_MESSAGE -> Component.literal(e.extra != null ? e.extra : "");

            // ВАЖНО: чтобы компилилось при добавлении новых ActionType в будущем
            default -> null;
        };
    }

    private static String backpackLabel(LogEntry e) {
        String id = java.util.Objects.toString(BackpackIds.fromSource(e.source), "рюкзак");
        try { String shortId = extractJsonString(e.extra, "shortId"); if (shortId != null && !shortId.isBlank()) return shortId; } catch (RuntimeException ignored) {}
        return id;
    }

    private static MutableComponent coordComponent(LogEntry e) {
        if ("*".equals(e.dim)) return Component.literal("координаты не определены").withStyle(ChatFormatting.GRAY);
        String coords = e.x + " " + e.y + " " + e.z;
        String cmd;
        // Keep dimension if known
        if (e.dim != null && !e.dim.isBlank()) {
            cmd = "/execute in " + e.dim + " run tp @s " + coords;
        } else {
            cmd = "/tp " + coords;
        }

        String coordsFmt = "(" + coords + ")";
        String dimFmt = (e.dim != null && !e.dim.isBlank()) ? e.dim : "unknown";
        MutableComponent hover = Component.literal("Телепортироваться в " + coordsFmt + " в измерении " + dimFmt)
                .withStyle(ChatFormatting.YELLOW);

        return Component.literal(coords).withStyle(ChatFormatting.GRAY)
                .withStyle(s -> s.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, cmd)))
                .withStyle(s -> s.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, hover)));
    }


    private static MutableComponent blockNameComponent(ServerLevel level, String blockStateSnbtOrId) {
        String id = extractBlockId(blockStateSnbtOrId);
        if (id == null) return Component.literal("блок не определён");
        var key = ResourceLocation.tryParse(id);
        if (key == null) return Component.literal(id);
        if (level != null && BuiltInRegistries.BLOCK.containsKey(key)) {
            return Component.translatableWithFallback(BuiltInRegistries.BLOCK.get(key).getDescriptionId(), id);
        }
        return Component.translatableWithFallback("block." + key.getNamespace() + "." + key.getPath().replace('/', '.'), id);
    }

    private static String extractBlockId(String s) {
        if (s == null || s.isBlank()) return null;
        String trimmed = s.trim();

        // If it's already a namespaced id
        if (!trimmed.startsWith("{") && trimmed.contains(":") && !trimmed.contains(" ")) {
            return trimmed;
        }

        var m = SNBT_NAME_QUOTED.matcher(trimmed);
        if (m.find()) return m.group(1);

        m = SNBT_NAME_BARE.matcher(trimmed);
        if (m.find()) return m.group(1);

        return null;
    }

    private static MutableComponent itemNameComponent(ServerLevel level, String itemStackSnbt) {
        // Лучший вариант: восстановить ItemStack из SNBT и взять отображаемое имя (локализуется на клиенте)
        if (level != null && itemStackSnbt != null && !itemStackSnbt.isBlank()) {
            ItemStack stack = NbtSerde.readItemStack(itemStackSnbt, level.registryAccess());
            if (stack != null && !stack.isEmpty()) {
                return stack.getHoverName().copy();
            }
        }

        String id = extractItemId(itemStackSnbt);
        if (id == null) return Component.literal("предмет не определён");
        var key = ResourceLocation.tryParse(id);
        if (key == null) return Component.literal(id);
        if (level != null && BuiltInRegistries.ITEM.containsKey(key)) {
            Item item = BuiltInRegistries.ITEM.get(key);
            return Component.translatableWithFallback(item.getDescriptionId(), id);
        }
        return Component.translatableWithFallback("item." + key.getNamespace() + "." + key.getPath().replace('/', '.'), id);
    }

    private static String extractItemId(String itemStackSnbt) {
        if (itemStackSnbt == null) return null;
        String raw = itemStackSnbt.strip();
        if (raw.contains(":") && ResourceLocation.tryParse(raw) != null) return raw;
        try {
            var m = ITEM_ID_QUOTED.matcher(itemStackSnbt);
            if (m.find()) return m.group(1);

            m = ITEM_ID_BARE.matcher(itemStackSnbt);
            if (m.find()) return m.group(1);
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Very small JSON-string extractor for our extra payloads.
     * We only need: {"key":"value"} style fields.
     */
    private static String extractJsonString(String json, String key) {
        if (json == null || json.isBlank() || key == null || key.isBlank()) return null;
        try {
            String needle = "\"" + key + "\":\"";
            int i = json.indexOf(needle);
            if (i < 0) return null;
            int p = i + needle.length();
            StringBuilder out = new StringBuilder();
            boolean esc = false;
            while (p < json.length()) {
                char c = json.charAt(p++);
                if (esc) {
                    // minimal unescape: \" and \\
                    out.append(c);
                    esc = false;
                    continue;
                }
                if (c == '\\') {
                    esc = true;
                    continue;
                }
                if (c == '"') break;
                out.append(c);
            }
            return out.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }
}
