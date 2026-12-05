package com.roften.avilixlogger.net;

import com.roften.avilixlogger.AvilixLoggerMod;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

public final class ClientReportViewPayloads {
    public static final int MAX_COMMANDS = 48;
    public static final int COMMAND_LENGTH = 256;
    private static final Pattern NICKNAME = Pattern.compile("[A-Za-z0-9_]{1,16}");

    private ClientReportViewPayloads() {}

    public static boolean validName(String value) {
        return NICKNAME.matcher(value).matches();
    }

    public enum Action { REQUEST, CACHED, COMMANDS, ACQUIRE }

    public record Query(long id, String name, Action action) implements CustomPacketPayload {
        public static final Type<Query> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(AvilixLoggerMod.MOD_ID, "client_report_view_query"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Query> CODEC = StreamCodec.of(
                (buf, query) -> {
                    buf.writeLong(query.id());
                    buf.writeUtf(query.name(), 16);
                    buf.writeEnum(query.action());
                }, buf -> new Query(buf.readLong(), buf.readUtf(16), buf.readEnum(Action.class)));

        @Override public Type<Query> type() { return TYPE; }
    }

    public record View(long id, String message, String player, long receivedAt, List<String> commands, List<String> matches,
                       ClientReportPayloads.Report report, List<String> matchedModIds) implements CustomPacketPayload {
        public static final Type<View> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(AvilixLoggerMod.MOD_ID, "client_report_view_v4"));
        public static final StreamCodec<RegistryFriendlyByteBuf, View> CODEC = StreamCodec.of(View::encode, View::decode);

        public View(long id, String message, String player, long receivedAt, List<String> commands, List<String> matches,
                    ClientReportPayloads.Report report) {
            this(id, message, player, receivedAt, commands, matches, report, List.of());
        }

        public View {
            matchedModIds = List.copyOf(matchedModIds);
            if (matchedModIds.size() > 512) throw new IllegalArgumentException("Too many matched mods");
            commands = List.copyOf(commands);
            matches = List.copyOf(matches);
            if (commands.size() > MAX_COMMANDS || matches.size() > 128) throw new IllegalArgumentException("Too many report command rows");
        }

        public static View message(long id, String message) {
            return new View(id, message, "", 0, List.of(), List.of(), null);
        }

        private static void encode(RegistryFriendlyByteBuf buf, View view) { encode(buf, view, ClientReportPayloads.Report.CODEC); }
        private static void encode(RegistryFriendlyByteBuf buf, View view, StreamCodec<RegistryFriendlyByteBuf, ClientReportPayloads.Report> codec) {
            buf.writeLong(view.id());
            buf.writeUtf(view.message(), 512);
            buf.writeUtf(view.player(), 16);
            buf.writeLong(view.receivedAt());
            buf.writeVarInt(view.commands().size());
            for (String command : view.commands()) buf.writeUtf(command, COMMAND_LENGTH);
            buf.writeVarInt(view.matches().size());
            for (String pack : view.matches()) buf.writeUtf(pack, 128);
            buf.writeVarInt(view.matchedModIds().size());
            for (String mod : view.matchedModIds()) buf.writeUtf(mod, 96);
            buf.writeBoolean(view.report() != null);
            if (view.report() != null) codec.encode(buf, view.report());
        }

        private static View decode(RegistryFriendlyByteBuf buf) { return decode(buf, ClientReportPayloads.Report.CODEC); }
        private static View decode(RegistryFriendlyByteBuf buf, StreamCodec<RegistryFriendlyByteBuf, ClientReportPayloads.Report> codec) {
            long id = buf.readLong();
            String message = buf.readUtf(512);
            String player = buf.readUtf(16);
            long receivedAt = buf.readLong();
            int count = buf.readVarInt();
            if (count < 0 || count > MAX_COMMANDS) throw new IllegalArgumentException("Invalid report command row count");
            List<String> commands = new ArrayList<>(count);
            for (int i = 0; i < count; i++) commands.add(buf.readUtf(COMMAND_LENGTH));
            int matchCount = buf.readVarInt();
            if (matchCount < 0 || matchCount > 128) throw new IllegalArgumentException("Invalid report match count");
            List<String> matches = new ArrayList<>(matchCount);
            for (int i = 0; i < matchCount; i++) matches.add(buf.readUtf(128));
            int modCount = buf.readVarInt();
            if (modCount < 0 || modCount > 512) throw new IllegalArgumentException("Invalid mod match count");
            var modMatches = new ArrayList<String>(modCount);
            for (int i = 0; i < modCount; i++) modMatches.add(buf.readUtf(96));
            var report = buf.readBoolean() ? codec.decode(buf) : null;
            return new View(id, message, player, receivedAt, commands, matches, report, modMatches);
        }

        @Override public Type<View> type() { return TYPE; }
    }
    public record FullView(View view) implements CustomPacketPayload {
        public static final Type<FullView> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(AvilixLoggerMod.MOD_ID, "client_report_view_v5"));
        public static final StreamCodec<RegistryFriendlyByteBuf, FullView> CODEC = StreamCodec.of(
                (buf, value) -> View.encode(buf, value.view(), ClientReportPayloads.Report.VIEW_CODEC),
                buf -> new FullView(View.decode(buf, ClientReportPayloads.Report.VIEW_CODEC)));
        @Override public Type<FullView> type() { return TYPE; }
    }

    public record LauncherView(View view) implements CustomPacketPayload {
        public static final Type<LauncherView> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(AvilixLoggerMod.MOD_ID, "client_report_view_v6"));
        public static final StreamCodec<RegistryFriendlyByteBuf, LauncherView> CODEC = StreamCodec.of(
                (buf, value) -> View.encode(buf, value.view(), ClientReportPayloads.Report.LAUNCHER_VIEW_CODEC),
                buf -> new LauncherView(View.decode(buf, ClientReportPayloads.Report.LAUNCHER_VIEW_CODEC)));
        @Override public Type<LauncherView> type() { return TYPE; }
    }

    public static final int HISTORY_PAGE_SIZE = 12;
    public static final int MAX_HISTORY_PAGES = 256;

    public record HistoryQuery(long id, String player, int page) implements CustomPacketPayload {
        public HistoryQuery {
            if (id <= 0 || !validName(player) || page < 1 || page > MAX_HISTORY_PAGES) {
                throw new IllegalArgumentException("Invalid client report history query");
            }
        }
        public static final Type<HistoryQuery> TYPE = new Type<>(
                ResourceLocation.fromNamespaceAndPath(AvilixLoggerMod.MOD_ID, "client_report_history_query"));
        public static final StreamCodec<RegistryFriendlyByteBuf, HistoryQuery> CODEC = StreamCodec.of(
                (buf, query) -> {
                    buf.writeLong(query.id());
                    buf.writeUtf(query.player(), 16);
                    buf.writeVarInt(query.page());
                }, buf -> new HistoryQuery(buf.readLong(), buf.readUtf(16), buf.readVarInt()));
        @Override public Type<HistoryQuery> type() { return TYPE; }
    }

    public record HistoryView(long id, int page, int pages, String status, List<String> rows) implements CustomPacketPayload {
        private static final int LINE_LENGTH = 768;

        public HistoryView {
            rows = List.copyOf(rows);
            if (page < 1 || page > MAX_HISTORY_PAGES || pages < 1 || pages > MAX_HISTORY_PAGES
                    || rows.size() > HISTORY_PAGE_SIZE) {
                throw new IllegalArgumentException("Invalid client report history page");
            }
        }
        public static final Type<HistoryView> TYPE = new Type<>(
                ResourceLocation.fromNamespaceAndPath(AvilixLoggerMod.MOD_ID, "client_report_history_view"));
        public static final StreamCodec<RegistryFriendlyByteBuf, HistoryView> CODEC = StreamCodec.of(
                (buf, view) -> {
                    buf.writeLong(view.id());
                    buf.writeVarInt(view.page());
                    buf.writeVarInt(view.pages());
                    buf.writeUtf(view.status(), 256);
                    buf.writeVarInt(view.rows().size());
                    for (String row : view.rows()) buf.writeUtf(row, LINE_LENGTH);
                }, buf -> {
                    long id = buf.readLong();
                    int page = buf.readVarInt();
                    int pages = buf.readVarInt();
                    String status = buf.readUtf(256);
                    int size = buf.readVarInt();
                    if (size < 0 || size > HISTORY_PAGE_SIZE) throw new IllegalArgumentException("Invalid history row count");
                    var rows = new ArrayList<String>(size);
                    for (int i = 0; i < size; i++) rows.add(buf.readUtf(LINE_LENGTH));
                    return new HistoryView(id, page, pages, status, rows);
                });
        @Override public Type<HistoryView> type() { return TYPE; }
    }
}
