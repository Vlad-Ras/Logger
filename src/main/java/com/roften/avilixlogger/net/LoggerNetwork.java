package com.roften.avilixlogger.net;

import com.roften.avilixlogger.AvilixLoggerMod;
import com.roften.avilixlogger.LoggerConfig;
import com.roften.avilixlogger.command.EntryRollbackCommand;
import com.roften.avilixlogger.core.ActionType;
import com.roften.avilixlogger.core.GuiEventVisibility;
import com.roften.avilixlogger.core.BlockChangeDetails;
import com.roften.avilixlogger.auth.AuthCoreBridge;
import com.roften.avilixlogger.core.ChatLogPager;
import com.roften.avilixlogger.core.LastQueryManager;
import com.roften.avilixlogger.core.LogEntry;
import com.roften.avilixlogger.core.LogQuery;
import com.roften.avilixlogger.core.LogText;
import com.roften.avilixlogger.core.LoggerServerData;
import com.roften.avilixlogger.core.LoggerRuntime;
import com.roften.avilixlogger.core.RollbackPlanManager;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * NeoForge (1.21+) payload-based networking for optional client GUI.
 *
 * Design goal:
 * - If the player has the client mod: /log gui opens an in-game screen and pulls log pages from server.
 * - If not: everything still works via chat commands. No disconnects.
 */
public final class LoggerNetwork {
    private LoggerNetwork() {}

    private static ThreadPoolExecutor createGuiExecutor(String threadNamePrefix, int threads, int queueSize) {
        ThreadFactory tf = new ThreadFactory() {
            private final AtomicInteger n = new AtomicInteger(1);

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, threadNamePrefix + n.getAndIncrement());
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            }
        };
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                threads, threads,
                30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queueSize),
                tf,
                new ThreadPoolExecutor.AbortPolicy()
        );
        // Client registration must not allocate server query threads. Idle server workers
        // also release their stacks; the same pool can serve a later integrated world.
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static final ThreadPoolExecutor PAGE_EXECUTOR = createGuiExecutor("AvilixLogger-GUI-PAGE-", 2, 256);
    private static final ThreadPoolExecutor DETAILS_EXECUTOR = createGuiExecutor("AvilixLogger-GUI-DETAILS-", 2, 128);
    private static final java.util.concurrent.ScheduledThreadPoolExecutor GUI_WATCHDOG_EXECUTOR = createWatchdog();

    private static ThreadPoolExecutor clientReportIo;
    private static ThreadPoolExecutor clientReportReadIo;

    static synchronized void executeClientReportIo(Runnable operation) {
        if (clientReportIo == null) clientReportIo = createGuiExecutor("AvilixLogger-CLIENT-REPORT-WRITE-", 2, 128);
        clientReportIo.execute(operation);
    }

    static synchronized void executeClientReportRead(Runnable operation) {
        if (clientReportReadIo == null) clientReportReadIo = createGuiExecutor("AvilixLogger-CLIENT-REPORT-READ-", 2, 64);
        clientReportReadIo.execute(operation);
    }

    private static void stopClientReportIo() {
        ThreadPoolExecutor reads;
        synchronized (LoggerNetwork.class) { reads = clientReportReadIo; clientReportReadIo = null; }
        if (reads != null) reads.shutdownNow();
        ThreadPoolExecutor executor;
        synchronized (LoggerNetwork.class) {
            executor = clientReportIo;
            clientReportIo = null;
        }
        if (executor == null) return;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) executor.shutdownNow();
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    static void executeClientReportQuery(Runnable query) {
        PAGE_EXECUTOR.execute(query);
    }

    private static java.util.concurrent.ScheduledThreadPoolExecutor createWatchdog() {
        var executor = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "AvilixLogger-GUI-WATCHDOG");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
        });
        executor.setRemoveOnCancelPolicy(true);
        executor.setKeepAliveTime(30, TimeUnit.SECONDS);
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static final long GUI_PAGE_LONG_QUERY_WARNING_MS = 6_500L;
    private static final long GUI_DETAILS_LONG_QUERY_WARNING_MS = 4_500L;

    private static final java.util.Map<java.util.UUID, Long> LAST_GUI_PAGE_REQUEST_AT =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<java.util.UUID, String> LAST_GUI_PAGE_REQUEST_SIG =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<java.util.UUID, Long> LAST_GUI_DETAILS_REQUEST_AT =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<java.util.UUID, String> LAST_GUI_DETAILS_REQUEST_SIG =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<java.util.UUID, Long> LATEST_GUI_PAGE_SEQ =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<java.util.UUID, Long> LATEST_GUI_DETAILS_SEQ =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<java.util.UUID, Long> PENDING_GUI_PAGE_SEQ =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<java.util.UUID, Long> PENDING_GUI_DETAILS_SEQ =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final AtomicLong GUI_PAGE_SEQ_GENERATOR = new AtomicLong();
    private static final AtomicLong GUI_DETAILS_SEQ_GENERATOR = new AtomicLong();

    /** Tracks which players actually have the client mod. */
    private static final Map<UUID, Boolean> CLIENT_PRESENT = new ConcurrentHashMap<>();
    /** Only peers which actually requested the new 2.1.24 channel receive broadcasts. */
    private static final java.util.Set<UUID> CAPTURE_SETTINGS_PEERS = ConcurrentHashMap.newKeySet();

    // Chat lookup has its own cursor and must never replace an active GUI time window.
    private record GuiSession(GuiFilters filters, int pageSize, boolean aggregated, LastQueryManager.State page) {}
    private static final Map<UUID, GuiSession> GUI_SESSIONS = new ConcurrentHashMap<>();

    public static boolean isClientPresent(ServerPlayer player) {
        return player != null && com.roften.avilixlogger.core.PermissionUtil.isAdministrator(player)
                && Boolean.TRUE.equals(CLIENT_PRESENT.get(player.getUUID()));
    }

    public static void clear(ServerPlayer player) {
        if (player != null) {
            UUID uuid = player.getUUID();
            CLIENT_PRESENT.remove(uuid);
            CartHistoryNetwork.logout(uuid);
            ClientReportNetwork.onLogout(player);
            ServerLogNetwork.logout(player);
            GUI_SESSIONS.remove(uuid);
            CAPTURE_SETTINGS_PEERS.remove(uuid);
            LAST_GUI_PAGE_REQUEST_AT.remove(uuid);
            LAST_GUI_PAGE_REQUEST_SIG.remove(uuid);
            LAST_GUI_DETAILS_REQUEST_AT.remove(uuid);
            LAST_GUI_DETAILS_REQUEST_SIG.remove(uuid);
            LATEST_GUI_PAGE_SEQ.remove(uuid);
            LATEST_GUI_DETAILS_SEQ.remove(uuid);
            PENDING_GUI_PAGE_SEQ.remove(uuid);
            PENDING_GUI_DETAILS_SEQ.remove(uuid);
            LastQueryManager.clear(player);
            ChatLogPager.clear(player);
            RollbackPlanManager.clear(uuid);
            EntryRollbackCommand.clear(uuid);
            pruneQueuedPageTasks(uuid);
            pruneQueuedDetailsTasks(uuid);
        }
    }

    public static void shutdown() {
        stopClientReportIo();
        ServerLogNetwork.stop();
        EntryRollbackCommand.clearAll();
        // Static registration survives an integrated-server restart. Invalidate requests
        // below, drop queued captures, and let idle workers time out instead of poisoning
        // the pools permanently for the next world.
        PAGE_EXECUTOR.getQueue().clear();
        DETAILS_EXECUTOR.getQueue().clear();
        for (Runnable task : GUI_WATCHDOG_EXECUTOR.getQueue()) {
            if (task instanceof java.util.concurrent.Future<?> future) future.cancel(false);
        }
        LAST_GUI_PAGE_REQUEST_AT.clear();
        LAST_GUI_PAGE_REQUEST_SIG.clear();
        LAST_GUI_DETAILS_REQUEST_AT.clear();
        LAST_GUI_DETAILS_REQUEST_SIG.clear();
        CLIENT_PRESENT.clear();
        CartHistoryNetwork.stop();
        GUI_SESSIONS.clear();
        CAPTURE_SETTINGS_PEERS.clear();
        LATEST_GUI_PAGE_SEQ.clear();
        LATEST_GUI_DETAILS_SEQ.clear();
        PENDING_GUI_PAGE_SEQ.clear();
        PENDING_GUI_DETAILS_SEQ.clear();
    }

    private static long nextGuiPageSeq(UUID playerId) {
        long seq = GUI_PAGE_SEQ_GENERATOR.incrementAndGet();
        LATEST_GUI_PAGE_SEQ.put(playerId, seq);
        PENDING_GUI_PAGE_SEQ.put(playerId, seq);
        return seq;
    }

    private static long nextGuiDetailsSeq(UUID playerId) {
        long seq = GUI_DETAILS_SEQ_GENERATOR.incrementAndGet();
        LATEST_GUI_DETAILS_SEQ.put(playerId, seq);
        PENDING_GUI_DETAILS_SEQ.put(playerId, seq);
        return seq;
    }

    private static void completeGuiPageSeq(UUID playerId, long seq) {
        if (playerId != null) PENDING_GUI_PAGE_SEQ.remove(playerId, seq);
    }

    private static void completeGuiDetailsSeq(UUID playerId, long seq) {
        if (playerId != null) PENDING_GUI_DETAILS_SEQ.remove(playerId, seq);
    }

    private static void pruneQueuedPageTasks(UUID playerId) {
        if (playerId == null) return;
        PAGE_EXECUTOR.getQueue().removeIf(r -> r instanceof GuiPageTask task && playerId.equals(task.playerId));
    }

    private static void pruneQueuedDetailsTasks(UUID playerId) {
        if (playerId == null) return;
        DETAILS_EXECUTOR.getQueue().removeIf(r -> r instanceof GuiDetailsTask task && playerId.equals(task.playerId));
    }

    private static LogRow statusRow(ServerLevel level, Component text) {
        String dim = level == null ? "" : level.dimension().location().toString();
        return new LogRow(0L, dim, 0, 0, 0, text, false, new long[0]);
    }

    private static void sendGuiPageStatus(ServerPlayer sp, ServerLevel level, LastQueryManager.State state, Component text, long requestId) {
        if (sp == null) return;
        String title = state == null || state.title == null ? "Логи" : state.title;
        int page = state == null ? 1 : state.pageIndex();
        boolean hasPrev = state != null && state.hasPrev();
        PacketDistributor.sendToPlayer(sp, new S2CLogPagePayload(title, page, hasPrev, false, List.of(statusRow(level, text)), requestId));
    }

    private static Component longPageQueryMessage() {
        return Component.literal("Запрос всё ещё обрабатывается. Он не будет обрезан; можно дождаться результата или изменить фильтры.")
                .withStyle(net.minecraft.ChatFormatting.YELLOW);
    }

    private static Component longDetailsQueryMessage() {
        return Component.literal("Детали всё ещё загружаются. Запрос продолжает выполняться в фоне.")
                .withStyle(net.minecraft.ChatFormatting.YELLOW);
    }

    private static void scheduleLongPageWarning(ServerPlayer sp, long seq, ServerLevel level, LastQueryManager.State state, long requestId) {
        if (sp == null) return;
        final UUID playerId = sp.getUUID();
        final java.lang.ref.WeakReference<ServerPlayer> ref = new java.lang.ref.WeakReference<>(sp);
        GUI_WATCHDOG_EXECUTOR.schedule(() -> {
            Long latestSeq = LATEST_GUI_PAGE_SEQ.get(playerId);
            Long pendingSeq = PENDING_GUI_PAGE_SEQ.get(playerId);
            if (latestSeq == null || latestSeq.longValue() != seq || pendingSeq == null || pendingSeq.longValue() != seq) return;
            ServerPlayer p = ref.get();
            if (p == null || p.server == null || !p.isAlive()) return;
            p.server.execute(() -> {
                Long serverLatestSeq = LATEST_GUI_PAGE_SEQ.get(playerId);
                Long serverPendingSeq = PENDING_GUI_PAGE_SEQ.get(playerId);
                if (serverLatestSeq == null || serverLatestSeq.longValue() != seq || serverPendingSeq == null || serverPendingSeq.longValue() != seq) return;
                ServerPlayer live = ref.get();
                if (live == null || live.server == null || !live.isAlive()) return;
                sendGuiPageStatus(live, level, state, longPageQueryMessage(), requestId);
            });
        }, GUI_PAGE_LONG_QUERY_WARNING_MS, TimeUnit.MILLISECONDS);
    }

    private static void scheduleLongDetailsWarning(ServerPlayer sp, long seq, C2SRequestDetailsPayload payload) {
        if (sp == null || payload == null) return;
        final UUID playerId = sp.getUUID();
        final java.lang.ref.WeakReference<ServerPlayer> ref = new java.lang.ref.WeakReference<>(sp);
        GUI_WATCHDOG_EXECUTOR.schedule(() -> {
            Long latestSeq = LATEST_GUI_DETAILS_SEQ.get(playerId);
            Long pendingSeq = PENDING_GUI_DETAILS_SEQ.get(playerId);
            if (latestSeq == null || latestSeq.longValue() != seq || pendingSeq == null || pendingSeq.longValue() != seq) return;
            ServerPlayer p = ref.get();
            if (p == null || p.server == null || !p.isAlive()) return;
            p.server.execute(() -> {
                Long serverLatestSeq = LATEST_GUI_DETAILS_SEQ.get(playerId);
                Long serverPendingSeq = PENDING_GUI_DETAILS_SEQ.get(playerId);
                if (serverLatestSeq == null || serverLatestSeq.longValue() != seq || serverPendingSeq == null || serverPendingSeq.longValue() != seq) return;
                ServerPlayer live = ref.get();
                if (live == null || live.server == null || !live.isAlive()) return;
                PacketDistributor.sendToPlayer(live, new S2CLogDetailsPayload(payload.entryId(), payload.mode(), List.of(longDetailsQueryMessage())));
            });
        }, GUI_DETAILS_LONG_QUERY_WARNING_MS, TimeUnit.MILLISECONDS);
    }

    private static Page errorPage(ServerLevel level, LastQueryManager.State state, String message) {
        String title = state == null || state.title == null ? "Логи" : state.title;
        int page = state == null ? 1 : state.pageIndex();
        boolean hasPrev = state != null && state.hasPrev();
        Component line = Component.literal(message == null || message.isBlank() ? "Ошибка запроса логов." : message)
                .withStyle(net.minecraft.ChatFormatting.RED);
        return new Page(title, page, hasPrev, false, List.of(statusRow(level, line)));
    }

    public static void registerPayloads(RegisterPayloadHandlersEvent event) {
        // IMPORTANT: client is optional. Channels must be OPTIONAL, иначе кикает клиентов без мода.
        PayloadRegistrar audit = event.registrar("1").optional();
        audit.playToClient(ClientReportPayloads.Request.TYPE, ClientReportPayloads.Request.CODEC,
                (payload, ctx) -> ctx.enqueueWork(() -> invokeClientHook("acceptClientReportRequest",
                        new Class<?>[]{ClientReportPayloads.Request.class, IPayloadContext.class}, new Object[]{payload, ctx})));
        audit.playToServer(ClientReportPayloads.Report.TYPE, ClientReportPayloads.Report.CODEC, ClientReportNetwork::receive);
        audit.playToServer(ClientReportPayloads.LauncherReport.TYPE, ClientReportPayloads.LauncherReport.CODEC,
                (payload, context) -> ClientReportNetwork.receive(payload.report(), context));
        audit.playToServer(ClientReportHashesPayload.TYPE, ClientReportHashesPayload.CODEC, ClientReportNetwork::receiveHashes);
        audit.playToServer(ClientReportStatusPayloads.Status.TYPE, ClientReportStatusPayloads.Status.CODEC, ClientReportNetwork::receiveStatus);
        audit.playToServer(ClientReportViewPayloads.Query.TYPE, ClientReportViewPayloads.Query.CODEC, ClientReportNetwork::handleView);
        audit.playToServer(ClientReportViewPayloads.HistoryQuery.TYPE, ClientReportViewPayloads.HistoryQuery.CODEC,
                ClientReportNetwork::handleHistoryView);
        audit.playToClient(ClientReportViewPayloads.HistoryView.TYPE, ClientReportViewPayloads.HistoryView.CODEC,
                (payload, ctx) -> ctx.enqueueWork(() -> invokeClientHook("acceptClientReportHistory",
                        new Class<?>[]{ClientReportViewPayloads.HistoryView.class}, new Object[]{payload})));
        audit.playToClient(ClientReportViewPayloads.FullView.TYPE, ClientReportViewPayloads.FullView.CODEC,
                (payload, ctx) -> ctx.enqueueWork(() -> invokeClientHook("acceptClientReportView",
                        new Class<?>[]{ClientReportViewPayloads.View.class}, new Object[]{payload.view()})));
        audit.playToClient(ClientReportViewPayloads.LauncherView.TYPE, ClientReportViewPayloads.LauncherView.CODEC,
                (payload, ctx) -> ctx.enqueueWork(() -> invokeClientHook("acceptClientReportView",
                        new Class<?>[]{ClientReportViewPayloads.View.class}, new Object[]{payload.view()})));
        audit.playToClient(ClientReportViewPayloads.View.TYPE, ClientReportViewPayloads.View.CODEC,
                (payload, ctx) -> ctx.enqueueWork(() -> invokeClientHook("acceptClientReportView",
                        new Class<?>[]{ClientReportViewPayloads.View.class}, new Object[]{payload})));

        audit.playToServer(ClientReportAlertPayloads.Query.TYPE, ClientReportAlertPayloads.Query.CODEC, ClientReportNetwork::handleAlerts);
        audit.playToClient(ClientReportAlertPayloads.View.TYPE, ClientReportAlertPayloads.View.CODEC,
                (payload, ctx) -> ctx.enqueueWork(() -> invokeClientHook("acceptClientReportAlerts",
                        new Class<?>[]{ClientReportAlertPayloads.View.class}, new Object[]{payload})));

        audit.playToServer(ServerLogPayloads.Query.TYPE, ServerLogPayloads.Query.CODEC, ServerLogNetwork::handle);
        audit.playToClient(ServerLogPayloads.View.TYPE, ServerLogPayloads.View.CODEC,
                (payload, ctx) -> ctx.enqueueWork(() -> invokeClientHook("acceptServerLog",
                        new Class<?>[]{ServerLogPayloads.View.class}, new Object[]{payload})));

        PayloadRegistrar r = event.registrar("16").optional();
        r.playToClient(S2CCaptureHealthPayload.TYPE,S2CCaptureHealthPayload.STREAM_CODEC,(payload,ctx)->ctx.enqueueWork(()->invokeClientHook("acceptCaptureHealth",new Class<?>[]{S2CCaptureHealthPayload.class},new Object[]{payload})));

        r.playToServer(C2SEntryTeleportPayload.TYPE,C2SEntryTeleportPayload.STREAM_CODEC,LoggerNetwork::handleEntryTeleport);
        r.playToClient(S2CEntryTeleportPayload.TYPE,S2CEntryTeleportPayload.STREAM_CODEC,(payload,ctx)->ctx.enqueueWork(()->invokeClientHook("acceptEntryTeleport",new Class<?>[]{S2CEntryTeleportPayload.class},new Object[]{payload})));
        r.playToServer(C2SLoggerActionPayload.TYPE,C2SLoggerActionPayload.STREAM_CODEC,LoggerActionNetwork::handle);
        r.playToClient(S2CLoggerActionResultPayload.TYPE,S2CLoggerActionResultPayload.STREAM_CODEC,(payload,ctx)->ctx.enqueueWork(()->invokeClientHook("acceptActionResult",new Class<?>[]{S2CLoggerActionResultPayload.class},new Object[]{payload})));
        r.playToServer(C2SCartActionPayload.TYPE,C2SCartActionPayload.STREAM_CODEC,CartHistoryNetwork::handleAction);
        r.playToServer(C2SCartHistoryPayload.TYPE, C2SCartHistoryPayload.STREAM_CODEC, CartHistoryNetwork::handle);
        r.playToClient(S2CCartHistoryPayload.TYPE, S2CCartHistoryPayload.STREAM_CODEC, (payload, ctx) -> ctx.enqueueWork(() -> invokeClientHook("acceptCart", new Class<?>[]{S2CCartHistoryPayload.class}, new Object[]{payload})));

        // Client -> Server
        r.playToServer(C2SHelloPayload.TYPE, C2SHelloPayload.STREAM_CODEC, LoggerNetwork::handleHello);
        r.playToServer(C2SOpenGuiPayload.TYPE, C2SOpenGuiPayload.STREAM_CODEC, LoggerNetwork::handleOpenGuiRequest);
        r.playToServer(C2SRequestPagePayload.TYPE, C2SRequestPagePayload.STREAM_CODEC, LoggerNetwork::handleRequestPage);
        r.playToServer(C2SRequestDetailsPayload.TYPE, C2SRequestDetailsPayload.STREAM_CODEC, LoggerNetwork::handleRequestDetails);
        r.playToServer(C2SInspectToolPayload.TYPE, C2SInspectToolPayload.STREAM_CODEC, LoggerNetwork::handleInspectTool);
        r.playToServer(C2SCaptureTypesPayload.TYPE, C2SCaptureTypesPayload.STREAM_CODEC, LoggerNetwork::handleCaptureTypes);

        // Server -> Client (отправляются только тем, у кого есть клиент-мод; запрос приходит с клиента)
        r.playToClient(S2COpenGuiPayload.TYPE, S2COpenGuiPayload.STREAM_CODEC, LoggerNetwork::handleOpenGuiClient);
        r.playToClient(S2CLogPagePayload.TYPE, S2CLogPagePayload.STREAM_CODEC, LoggerNetwork::handleLogPageClient);
        r.playToClient(S2CLogDetailsPayload.TYPE, S2CLogDetailsPayload.STREAM_CODEC, LoggerNetwork::handleDetailsClient);
        r.playToClient(S2CInspectToolPayload.TYPE, S2CInspectToolPayload.STREAM_CODEC, LoggerNetwork::handleInspectToolClient);
        r.playToClient(S2CCaptureTypesPayload.TYPE, S2CCaptureTypesPayload.STREAM_CODEC,
                (payload,ctx)->ctx.enqueueWork(()->invokeClientHook("acceptCaptureTypes",new Class<?>[]{S2CCaptureTypesPayload.class},new Object[]{payload})));
        r.playToClient(S2CRollbackPreviewPayload.TYPE, S2CRollbackPreviewPayload.STREAM_CODEC, LoggerNetwork::handleRollbackPreviewClient);
    }

    // -------- client handlers (reflection-dispatched) --------

    private static void handleOpenGuiClient(S2COpenGuiPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> invokeClientHook("open", new Class<?>[] { boolean.class, String.class }, new Object[] { payload.createAvailable(), payload.timeZone() }));
    }

    private static void handleLogPageClient(S2CLogPagePayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> invokeClientHook("acceptPage", new Class<?>[] { S2CLogPagePayload.class }, new Object[] { payload }));
    }

    private static void handleDetailsClient(S2CLogDetailsPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> invokeClientHook("acceptDetails", new Class<?>[] { S2CLogDetailsPayload.class }, new Object[] { payload }));
    }

    private static void handleInspectToolClient(S2CInspectToolPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> invokeClientHook("acceptInspectTool", new Class<?>[] { S2CInspectToolPayload.class }, new Object[] { payload }));
    }

    private static void handleRollbackPreviewClient(S2CRollbackPreviewPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> invokeClientHook("acceptRollbackPreview", new Class<?>[] { S2CRollbackPreviewPayload.class }, new Object[] { payload }));
    }

    private static void invokeClientHook(String method, Class<?>[] sig, Object[] args) {
        try {
            // Avoid classloading on dedicated server.
            Class<?> c = Class.forName("com.roften.avilixlogger.client.gui.LogViewerClientHooks");
            c.getMethod(method, sig).invoke(null, args);
        } catch (Throwable ignored) {
            // No client mod / wrong side / or a mismatched version — GUI just won't be available.
        }
    }

    private static final class GuiPageTask implements Runnable {
        private final UUID playerId;
        private final java.lang.ref.WeakReference<ServerPlayer> playerRef;
        private final long seq;
        private final ServerLevel level;
        private final LastQueryManager.State snapshotState;
        private final boolean aggregated;
        private final GuiFilters filters;
        private final int pageSize;
        private final int targetPage;
        private final long requestId;
        private boolean needsPageProbe;

        private GuiPageTask(ServerPlayer sp, long seq, ServerLevel level, LastQueryManager.State snapshotState,
                            boolean aggregated, GuiFilters filters, int pageSize, int targetPage, long requestId) {
            this.playerId = sp.getUUID();
            this.playerRef = new java.lang.ref.WeakReference<>(sp);
            this.seq = seq;
            this.level = level;
            this.snapshotState = snapshotState;
            this.aggregated = aggregated;
            this.filters = filters;
            this.pageSize = C2SRequestPagePayload.clampPageSize(pageSize);
            this.targetPage = targetPage;
            this.requestId = requestId;
        }

        @Override
        public void run() {
            boolean rescheduled = false;
            try {
                if (!AuthCoreBridge.isAuthorized(level.getServer())) return;
                Long latestSeq = LATEST_GUI_PAGE_SEQ.get(playerId);
                if (latestSeq == null || latestSeq.longValue() != seq) return;

                Page page;
                try {
                    java.util.function.BooleanSupplier cancelled = () -> Thread.currentThread().isInterrupted()
                            || !Long.valueOf(seq).equals(LATEST_GUI_PAGE_SEQ.get(playerId));
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    for (int advanced = 0; targetPage > snapshotState.pageIndex() && !cancelled.getAsBoolean(); advanced++) {
                        if (needsPageProbe || !snapshotState.hasNext()) {
                            buildPage(level, snapshotState, aggregated, filters, pageSize, cancelled, false);
                        }
                        if (!snapshotState.hasNext() || !advanceGuiCursor(snapshotState)) break;
                        needsPageProbe = true;
                        if (targetPage > snapshotState.pageIndex() && (advanced >= 7 || System.nanoTime() >= deadline)) {
                            // Let other journal queries run between batches of cursor advances.
                            try {
                                PAGE_EXECUTOR.execute(this);
                                rescheduled = true;
                                return;
                            } catch (java.util.concurrent.RejectedExecutionException busy) {
                                break;
                            }
                        }
                    }
                    if (cancelled.getAsBoolean()) return;
                    page = buildPage(level, snapshotState, aggregated, filters, pageSize, cancelled, true);
                    if (targetPage > page.pageIndex && page.hasNext) {
                        page = new Page(page.title + " · очередь занята, цель: стр. " + targetPage,
                                page.pageIndex, page.hasPrev, true, page.rows);
                    }
                } catch (Throwable t) {
                    if (LoggerRuntime.isInitializing()) {
                        page = errorPage(level, snapshotState, "ClickHouse подключается. Повтори запрос через несколько секунд.");
                    } else {
                        AvilixLoggerMod.LOGGER.error("[AvilixLogger] GUI page query failed", t);
                        page = errorPage(level, snapshotState, "Ошибка запроса логов. Смотри server log.");
                    }
                }

                latestSeq = LATEST_GUI_PAGE_SEQ.get(playerId);
                if (latestSeq == null || latestSeq.longValue() != seq) return;

                ServerPlayer sp = playerRef.get();
                if (sp == null || sp.server == null || !sp.isAlive()) return;

                final Page pageToSend = page;
                sp.server.execute(() -> {
                    Long serverLatestSeq = LATEST_GUI_PAGE_SEQ.get(playerId);
                    if (serverLatestSeq == null || serverLatestSeq.longValue() != seq) return;

                    ServerPlayer livePlayer = playerRef.get();
                    if (livePlayer == null || livePlayer.server == null || !livePlayer.isAlive()) return;

                    var session = GUI_SESSIONS.get(playerId);
                    if (!hasGuiPermission(livePlayer) || !AuthCoreBridge.isAuthorized(livePlayer.server)) return;
                    if (session != null) GUI_SESSIONS.replace(playerId, session, new GuiSession(filters, pageSize, aggregated, snapshotState));

                    PacketDistributor.sendToPlayer(livePlayer,
                            new S2CLogPagePayload(
                                    pageToSend.title,
                                    pageToSend.pageIndex,
                                    pageToSend.hasPrev,
                                    pageToSend.hasNext,
                                    pageToSend.rows, requestId
                            ));
                });
            } finally {
                if (!rescheduled) completeGuiPageSeq(playerId, seq);
            }
        }
    }

    private static final class GuiDetailsTask implements Runnable {
        private final UUID playerId;
        private final java.lang.ref.WeakReference<ServerPlayer> playerRef;
        private final long seq;
        private final ServerLevel level;
        private final C2SRequestDetailsPayload payload;

        private GuiDetailsTask(ServerPlayer sp, long seq, ServerLevel level, C2SRequestDetailsPayload payload) {
            this.playerId = sp.getUUID();
            this.playerRef = new java.lang.ref.WeakReference<>(sp);
            this.seq = seq;
            this.level = level;
            this.payload = payload;
        }

        @Override
        public void run() {
            try {
                if (!AuthCoreBridge.isAuthorized(level.getServer())) return;
                Long latestSeq = LATEST_GUI_DETAILS_SEQ.get(playerId);
                if (latestSeq == null || latestSeq.longValue() != seq) return;

                List<Component> lines;
                try {
                    lines = switch (payload.mode()) {
                        case RAW -> buildRawLines(level, payload.entryId(), payload.rawIds());
                        case DETAILS -> buildDetailsLines(level, payload.entryId(), payload.rawIds());
                        case JSON -> buildJsonLines(level, payload.entryId());
                    };
                } catch (Throwable t) {
                    if (LoggerRuntime.isInitializing()) {
                        lines = List.of(Component.literal("ClickHouse подключается. Повтори запрос через несколько секунд.")
                                .withStyle(net.minecraft.ChatFormatting.YELLOW));
                    } else {
                        AvilixLoggerMod.LOGGER.error("[AvilixLogger] GUI details query failed", t);
                        lines = List.of(Component.literal("Ошибка загрузки деталей. Смотри server log.").withStyle(net.minecraft.ChatFormatting.RED));
                    }
                }

                latestSeq = LATEST_GUI_DETAILS_SEQ.get(playerId);
                if (latestSeq == null || latestSeq.longValue() != seq) return;

                ServerPlayer sp = playerRef.get();
                if (sp == null || sp.server == null || !sp.isAlive()) return;

                final List<Component> linesToSend = lines;
                sp.server.execute(() -> {
                    Long serverLatestSeq = LATEST_GUI_DETAILS_SEQ.get(playerId);
                    if (serverLatestSeq == null || serverLatestSeq.longValue() != seq) return;

                    ServerPlayer livePlayer = playerRef.get();
                    if (livePlayer == null || livePlayer.server == null || !livePlayer.isAlive()) return;

                    if(!hasGuiPermission(livePlayer)&&!CartHistoryNetwork.detailsAllowed(livePlayer)){
                        PacketDistributor.sendToPlayer(livePlayer,new S2CLogDetailsPayload(payload.entryId(),payload.mode(),List.of(Component.literal("Авторизация или права изменились"))));return;
                    }
                    PacketDistributor.sendToPlayer(livePlayer,
                            new S2CLogDetailsPayload(payload.entryId(), payload.mode(), linesToSend));
                });
            } finally {
                completeGuiDetailsSeq(playerId, seq);
            }
        }
    }

    // -------- handlers --------

    private static void handleHello(C2SHelloPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (ctx.player() instanceof ServerPlayer sp) {
                if (!com.roften.avilixlogger.core.PermissionUtil.isAdministrator(sp)) return;
                CLIENT_PRESENT.put(sp.getUUID(), true);
                sendCaptureHealth(sp);
            }
        });
    }

    private static void handleOpenGuiRequest(C2SOpenGuiPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            if (!Boolean.TRUE.equals(CLIENT_PRESENT.get(sp.getUUID()))) return; // client addon absent
            if (!hasGuiPermission(sp)) return;
            PacketDistributor.sendToPlayer(sp, new S2COpenGuiPayload());
            sendCaptureHealth(sp);
        });
    }

    public static void sendCaptureHealth(ServerPlayer player) {
        if (!player.connection.hasChannel(S2CCaptureHealthPayload.TYPE) || !hasGuiPermission(player)) return;
        var state = !LoggerConfig.isEnabled() ? S2CCaptureHealthPayload.State.DISABLED
                : com.roften.avilixlogger.core.ServerCaptureGuard.paused() ? S2CCaptureHealthPayload.State.PAUSED
                : com.roften.avilixlogger.core.ServerCaptureGuard.last() != null ? S2CCaptureHealthPayload.State.RESUMED
                : S2CCaptureHealthPayload.State.ACTIVE;
        PacketDistributor.sendToPlayer(player, new S2CCaptureHealthPayload(state,
                com.roften.avilixlogger.core.ServerCaptureGuard.report()));
    }
    public static void broadcastCaptureHealth(net.minecraft.server.MinecraftServer server){
        for(var player:server.getPlayerList().getPlayers())if(Boolean.TRUE.equals(CLIENT_PRESENT.get(player.getUUID())))sendCaptureHealth(player);
    }
    private static void handleCaptureTypes(C2SCaptureTypesPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp) || !hasGuiPermission(sp)) return;
            CAPTURE_SETTINGS_PEERS.add(sp.getUUID());
            var data = LoggerServerData.get(sp.getServer().overworld());
            boolean editor = hasAdminPermission(sp);
            boolean success = true;
            String message = "";
            long current = data.captureMask();
            var currentHandlers = data.disabledHandlers();
            int currentRevision = data.captureRevision();
            com.roften.avilixlogger.core.CaptureTypePolicy.install(current);
            if (payload.action() != C2SCaptureTypesPayload.Action.QUERY) {
                if (!editor) {
                    success = false;
                    message = "Недостаточно прав для изменения логирования";
                } else if (payload.expectedRevision() != data.captureRevision()) {
                    success = false;
                    message = "Настройки изменены другим администратором: обновите состояние";
                } else {
                    long next = current;
                    var nextHandlers = new java.util.HashSet<>(currentHandlers);
                    switch (payload.action()) {
                        case SET -> {
                            var handler = com.roften.avilixlogger.core.CaptureHandlers.fromPreset(payload.preset());
                            if (handler != null) {
                                if (payload.enabled()) nextHandlers.remove(handler.key());
                                else nextHandlers.add(handler.key());
                            } else if (payload.preset() < 1 || payload.preset() > com.roften.avilixlogger.core.CaptureTypePolicy.GROUPS) {
                                success = false;
                                message = "Неизвестный тип событий";
                            } else {
                                next = com.roften.avilixlogger.core.CaptureTypePolicy.changed(current,payload.preset(),payload.enabled());
                            }
                        }
                        case ENABLE_ALL -> next = 0;
                        case ENABLE_HANDLERS -> nextHandlers.clear();
                        case DISABLE_HANDLERS -> {
                            for (var handler : com.roften.avilixlogger.core.CaptureHandlers.values()) nextHandlers.add(handler.key());
                        }
                        case DISABLE_ALL -> next = com.roften.avilixlogger.core.CaptureTypePolicy.ALL_DISABLED;
                        default -> {}
                    }
                    if (nextHandlers.size() > 2048) {
                        success = false;
                        message = "Слишком много отключённых обработчиков";
                    }
                    if (success && (next != current || !nextHandlers.equals(currentHandlers))) {
                        data.setCaptureSettings(next, nextHandlers);
                        com.roften.avilixlogger.AvilixLoggerMod.LOGGER.info(
                                "[AvilixLogger] {} updated capture settings (action {}, control {}, enabled {})",
                                sp.getGameProfile().getName(),payload.action(),payload.preset(),payload.enabled());
                        message = "Применено без перезапуска; настройка сохранена в мире";
                    } else if (success) message = "Настройки без изменений";
                }
            }
            var handlers = java.util.List.copyOf(data.disabledHandlers());
            var state = new S2CCaptureTypesPayload(data.captureMask(),data.captureRevision(),editor,success,message,handlers);
            PacketDistributor.sendToPlayer(sp,state);
            if (success && data.captureRevision() != currentRevision) {
                // Keep other connected administrators' GUIs in sync.
                for (var other : sp.getServer().getPlayerList().getPlayers()) {
                    if (other == sp || !CAPTURE_SETTINGS_PEERS.contains(other.getUUID()) || !hasGuiPermission(other)) continue;
                    PacketDistributor.sendToPlayer(other,new S2CCaptureTypesPayload(
                            data.captureMask(),data.captureRevision(),hasAdminPermission(other),true,
                            "Другой администратор изменил настройки логирования", handlers));
                }
            }
        });
    }

    private static void handleInspectTool(C2SInspectToolPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            if (!hasGuiPermission(sp)) return;

            boolean canEdit = hasAdminPermission(sp);
            LoggerServerData data = LoggerServerData.get(sp.serverLevel());
            C2SInspectToolPayload.Action action = payload == null || payload.action() == null
                    ? C2SInspectToolPayload.Action.QUERY
                    : payload.action();
            Component result = Component.empty();
            boolean success = true;

            if (action == C2SInspectToolPayload.Action.SET) {
                if (!canEdit) {
                    success = false;
                    result = Component.translatable("gui.avilixlogger.inspect_tool.no_permission")
                            .withStyle(net.minecraft.ChatFormatting.RED);
                } else {
                    String rawId = payload.itemId() == null ? "" : payload.itemId().trim().toLowerCase(java.util.Locale.ROOT);
                    ResourceLocation id = ResourceLocation.tryParse(rawId);
                    if (id == null || net.minecraft.core.registries.BuiltInRegistries.ITEM.get(id) == net.minecraft.world.item.Items.AIR) {
                        success = false;
                        result = Component.translatable("gui.avilixlogger.inspect_tool.invalid", rawId)
                                .withStyle(net.minecraft.ChatFormatting.RED);
                    } else {
                        data.setInspectToolItemId(id.toString());
                        result = Component.translatable("gui.avilixlogger.inspect_tool.saved", id.toString())
                                .withStyle(net.minecraft.ChatFormatting.GREEN);
                    }
                }
            } else if (action == C2SInspectToolPayload.Action.RESET) {
                if (!canEdit) {
                    success = false;
                    result = Component.translatable("gui.avilixlogger.inspect_tool.no_permission")
                            .withStyle(net.minecraft.ChatFormatting.RED);
                } else {
                    data.resetInspectToolItemId();
                    result = Component.translatable("gui.avilixlogger.inspect_tool.reset_done", data.getInspectToolItemId())
                            .withStyle(net.minecraft.ChatFormatting.GREEN);
                }
            }

            PacketDistributor.sendToPlayer(sp, new S2CInspectToolPayload(
                    data.getInspectToolItemId(), canEdit, success, result));
        });
    }

    private static void handleEntryTeleport(C2SEntryTeleportPayload payload,IPayloadContext ctx) {
        ctx.enqueueWork(()->{
            if(!(ctx.player() instanceof ServerPlayer player))return;
            if(!hasGuiPermission(player)) {
                PacketDistributor.sendToPlayer(player,new S2CEntryTeleportPayload(payload.request(),S2CEntryTeleportPayload.State.FAILURE,"Нет прав на переход из журнала."));return;
            }
            com.roften.avilixlogger.command.EntryPositionCommand.request(player.createCommandSourceStack(),payload.entryId(),
                    result->PacketDistributor.sendToPlayer(player,new S2CEntryTeleportPayload(payload.request(),result.state(),result.message().getString())));
        });
    }

    private static void handleRequestPage(C2SRequestPagePayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;

            long now = System.currentTimeMillis();
            int pageSize = C2SRequestPagePayload.clampPageSize(payload.pageSize());
            String requestSig = payload.nav() + "|" + payload.aggregated() + "|" + payload.filters()
                    + "|" + pageSize + "|" + payload.targetPage() + "|" + payload.requestId();
            long last = LAST_GUI_PAGE_REQUEST_AT.getOrDefault(sp.getUUID(), 0L);
            String lastSig = LAST_GUI_PAGE_REQUEST_SIG.get(sp.getUUID());

            if (now - last < 300 && java.util.Objects.equals(lastSig, requestSig)) {
                return; // игнорируем только дубль того же самого GUI-запроса
            }
            LAST_GUI_PAGE_REQUEST_AT.put(sp.getUUID(), now);
            LAST_GUI_PAGE_REQUEST_SIG.put(sp.getUUID(), requestSig);


            if (!hasGuiPermission(sp)) {
                PacketDistributor.sendToPlayer(sp, new S2CLogPagePayload("Logger", 1, false, false,
                        List.of(new LogRow(0L, sp.serverLevel().dimension().location().toString(), 0, 0, 0,
                                Component.literal("Нет прав на GUI (avilixlogger.gui)").withStyle(net.minecraft.ChatFormatting.RED), false, new long[0])), payload.requestId()));
                return;
            }

            GuiFilters gf = payload.filters() == null ? GuiFilters.DEFAULT : payload.filters();
            long seq = nextGuiPageSeq(sp.getUUID());
            UUID playerId = sp.getUUID();
            GuiSession session = GUI_SESSIONS.get(playerId);
            boolean restart = session == null || !session.filters().equals(gf) || session.pageSize() != pageSize
                    || session.aggregated() != payload.aggregated() || payload.nav() == C2SRequestPagePayload.Nav.FIRST;
            if (restart) {
                var cursors = new ArrayDeque<Long>();
                cursors.addLast(0L);
                var query = buildBaseGuiQuery(sp, gf, pageSize);
                session = new GuiSession(gf, pageSize, payload.aggregated(), new LastQueryManager.State(query, cursors, guiTimeTitle(query, gf)));
                GUI_SESSIONS.put(playerId, session);
            }
            LastQueryManager.State liveState = session.page();
            ServerLevel lvl = safeLevel(sp, liveState.baseQuery.dim);
            if (lvl == null) lvl = sp.serverLevel();

            LastQueryManager.State snapshotState = new LastQueryManager.State(
                    liveState.baseQuery.copy(),
                    new ArrayDeque<>(liveState.cursors),
                    liveState.title
            );
            snapshotState.cursorTimes.putAll(liveState.cursorTimes);
            snapshotState.nextCursorTsCandidate = liveState.nextCursorTsCandidate;
            snapshotState.nextCursorCandidate = liveState.nextCursorCandidate();
            snapshotState.hasNext = liveState.hasNext();
            int targetPage = switch (payload.nav()) {
                case JUMP -> payload.targetPage();
                case NEXT -> restart ? 1 : Math.min(C2SRequestPagePayload.MAX_PAGE_NUMBER, liveState.pageIndex() + 1);
                case PREV -> Math.max(1, liveState.pageIndex() - 1);
                default -> liveState.pageIndex();
            };
            if (targetPage < snapshotState.pageIndex()) {
                while (targetPage < snapshotState.pageIndex()) snapshotState.cursorTimes.remove(snapshotState.cursors.removeLast());
                snapshotState.hasNext = false;
            }
            ServerLevel finalLvl = lvl;

            pruneQueuedPageTasks(sp.getUUID());
            if (PAGE_EXECUTOR.getQueue().remainingCapacity() <= 0) {
                pruneQueuedPageTasks(sp.getUUID());
            }

            sendGuiPageStatus(sp, finalLvl, snapshotState, Component.literal("Загрузка логов...").withStyle(net.minecraft.ChatFormatting.AQUA), payload.requestId());

            try {
                PAGE_EXECUTOR.execute(new GuiPageTask(
                        sp, seq, finalLvl, snapshotState, payload.aggregated(), gf, pageSize, targetPage, payload.requestId()));
                scheduleLongPageWarning(sp, seq, finalLvl, liveState, payload.requestId());
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                completeGuiPageSeq(sp.getUUID(), seq);
                sendGuiPageStatus(sp, finalLvl, snapshotState, Component.literal("Очередь GUI-запросов перегружена. Повтори запрос через пару секунд.").withStyle(net.minecraft.ChatFormatting.RED), payload.requestId());
            }
        });
    }

    private static void handleRequestDetails(C2SRequestDetailsPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            if (!hasGuiPermission(sp)&&!CartHistoryNetwork.detailsAllowed(sp)) {
                PacketDistributor.sendToPlayer(sp,new S2CLogDetailsPayload(payload.entryId(),payload.mode(),List.of(Component.literal("Нет доступа к подробностям записи"))));return;
            }

            long now = System.currentTimeMillis();
            String requestSig = payload.mode().name() + "|" + payload.entryId() + "|" + payload.dimHint() + "|" + (payload.rawIds() == null ? 0 : java.util.Arrays.hashCode(payload.rawIds()));
            long last = LAST_GUI_DETAILS_REQUEST_AT.getOrDefault(sp.getUUID(), 0L);
            String lastSig = LAST_GUI_DETAILS_REQUEST_SIG.get(sp.getUUID());
            if (now - last < 250 && java.util.Objects.equals(lastSig, requestSig)) {
                return;
            }
            LAST_GUI_DETAILS_REQUEST_AT.put(sp.getUUID(), now);
            LAST_GUI_DETAILS_REQUEST_SIG.put(sp.getUUID(), requestSig);

            // Resolve level
            ServerLevel lvl = safeLevel(sp, payload.dimHint());
            if (lvl == null) {
                var session = GUI_SESSIONS.get(sp.getUUID());
                lvl = session != null ? safeLevel(sp, session.page().baseQuery.dim) : null;
            }
            if (lvl == null) lvl = sp.serverLevel();

            long seq = nextGuiDetailsSeq(sp.getUUID());
            ServerLevel finalLvl = lvl;
            pruneQueuedDetailsTasks(sp.getUUID());
            if (DETAILS_EXECUTOR.getQueue().remainingCapacity() <= 0) {
                pruneQueuedDetailsTasks(sp.getUUID());
            }
            try {
                DETAILS_EXECUTOR.execute(new GuiDetailsTask(sp, seq, finalLvl, payload));
                scheduleLongDetailsWarning(sp, seq, payload);
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                completeGuiDetailsSeq(sp.getUUID(), seq);
                PacketDistributor.sendToPlayer(sp, new S2CLogDetailsPayload(payload.entryId(), payload.mode(),
                        List.of(Component.literal("Очередь деталей GUI перегружена. Повтори запрос.").withStyle(net.minecraft.ChatFormatting.RED))));
            }
        });
    }

    // -------- server-side helpers --------

    private static ServerLevel safeLevel(ServerPlayer sp, String dimId) {
        if (sp == null || sp.server == null || dimId == null || dimId.isBlank()) return null;
        try {
            var key = net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION, ResourceLocation.parse(dimId));
            return sp.server.getLevel(key);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String guiTimeTitle(LogQuery query, GuiFilters filters) {
        if (filters.absoluteSinceTs() < 0) return "Логи (GUI)";
        var format = java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss[.SSS]")
                .withZone(java.time.ZoneId.systemDefault());
        String from = query.sinceTs == 0 ? "" : format.format(java.time.Instant.ofEpochMilli(query.sinceTs));
        String until = format.format(java.time.Instant.ofEpochMilli(query.untilTs));
        if (from.isEmpty()) return "Логи · до " + until;
        if (filters.absoluteUntilTs() < 0) return "Логи · с " + from;
        return "Логи · " + from + " — " + until;
    }

    private static LogQuery buildBaseGuiQuery(ServerPlayer sp, GuiFilters gf, int pageSize) {
        LogQuery q = new LogQuery();
        if (gf != null) q.guiVisibility = gf.visibility();
        ServerLevel level = sp.serverLevel();

        (gf == null ? GuiFilters.DEFAULT : gf).applyTime(q, System.currentTimeMillis());

        // Radius: custom blocks override presets. Radius=0 means WORLD.
        int r;
        int customRadius = gf != null ? gf.customRadiusBlocks() : -1;
        if (customRadius >= 0) {
            r = customRadius;
        } else {
            // Presets (blocks): 5, 20, 50, WORLD
            int[] radii = new int[] { 5, 20, 50, 0 };
            int ridx = gf != null ? gf.radiusPresetIdx() : 1;
            if (ridx < 0 || ridx >= radii.length) ridx = 1;
            r = radii[ridx];
        }
        if (r > 0) {
            q.dim = level.dimension().location().toString();
            q.minPos = sp.blockPosition().offset(-r, -r, -r);
            q.maxPos = sp.blockPosition().offset(r, r, r);
        } else {
            // GUI radius WORLD means global lookup across all logged dimensions, not just the player's current one.
            // ClickHouse treats dim="*" as a query across every logged dimension.
            q.dim = "*";
            q.minPos = null;
            q.maxPos = null;
        }

        var spatialModule=com.roften.avilixlogger.core.ModLogFilters.find(gf!=null?gf.typePresetIdx():0);
        if(spatialModule!=null && spatialModule.preset()==14) {
            q.dim=level.dimension().location().toString();
            com.roften.avilixlogger.core.ChunkLogSearch.radius(q,sp.blockPosition(),customRadius,gf.radiusPresetIdx());
        }

        q.includeIntersectingClaims=true;

        // Actor
        if (gf != null && gf.actor() != null && !gf.actor().isBlank()) {
            q.actorName = gf.actor().trim();
        }

        // Planes: reuse gf.train() as an OWNER filter (like AirPlanesLogger lookup)
        if (gf != null && gf.typePresetIdx() == 8 && gf.train() != null && !gf.train().isBlank()) {
            q.owner = gf.train().trim();
        }

        if (gf != null) {
            q.textFilter = gf.search() == null ? "" : gf.search().trim();
            q.textAliases=gf.searchIds();q.blockAliases=gf.blockIds();
            q.planeOnly = gf.typePresetIdx() == 8;
            var constructionKind = com.roften.avilixlogger.core.CreateContraptionKind.forGuiPreset(gf.typePresetIdx());
            if ((gf.typePresetIdx() < 13 && gf.typePresetIdx() != 8 && gf.typePresetIdx() != 10 && constructionKind == com.roften.avilixlogger.core.CreateContraptionKind.UNKNOWN)
                    || constructionKind == com.roften.avilixlogger.core.CreateContraptionKind.TRAIN) q.trainNameFilter = gf.train();
            String blockNeedle = normalizeFilterNeedle(gf.blockId());
            if (!blockNeedle.isBlank()) q.blockIdFilter = blockNeedle;

            String planeNeedle = normalizeFilterNeedle(gf.planeName());
            if (gf.typePresetIdx() == 8 && !planeNeedle.isBlank()) q.planeNameFilter = planeNeedle;

            if (gf.typePresetIdx() == 6) q.extraTextFilter = "cannon";
        }

        // Types (preset index)
        q.types = mapTypePreset(gf != null ? gf.typePresetIdx() : 0);
        var module = com.roften.avilixlogger.core.ModLogFilters.find(gf != null ? gf.typePresetIdx() : 0);
        if (module != null) {
            q.sourcePrefix = module.sourcePrefix();
            q.types = com.roften.avilixlogger.core.ModLogFilters.types(gf.typePresetIdx());
            // The existing contextual ID field becomes a module evidence search, never a train-name predicate.
            if (gf.train() != null && !gf.train().isBlank()) q.extraTextFilter = gf.train().trim();
        }
        if (gf != null) {
            var kind = com.roften.avilixlogger.core.CreateContraptionKind.forGuiPreset(gf.typePresetIdx());
            if (kind != com.roften.avilixlogger.core.CreateContraptionKind.UNKNOWN
                    && kind != com.roften.avilixlogger.core.CreateContraptionKind.MINECART) {
                q.sourcePrefix = kind == com.roften.avilixlogger.core.CreateContraptionKind.TRAIN ? "create:train" : kind.prefix();
                String value = gf.train() == null ? "" : gf.train().trim();
                if (!value.isBlank() && kind == com.roften.avilixlogger.core.CreateContraptionKind.TRAIN) {
                    try { q.constructionId = java.util.UUID.fromString(value); q.trainNameFilter = null; }
                    catch (IllegalArgumentException ignored) {}
                }
                if (!value.isBlank() && kind != com.roften.avilixlogger.core.CreateContraptionKind.TRAIN) {
                    try { q.sourcePrefix = kind.prefix() + java.util.UUID.fromString(value) + ":"; }
                    catch (IllegalArgumentException ignored) { q.extraTextFilter = value; }
                }
            }
        }
        if (gf != null && gf.typePresetIdx() == 9) {
            q.sourcePrefix = "create:cart:";
            String value = gf.train() == null ? "" : gf.train().trim();
            if (!value.isBlank()) {
                try { q.cartId = java.util.UUID.fromString(value); }
                catch (IllegalArgumentException ignored) { q.extraTextFilter = value; }
            }
        }
        if (gf != null && gf.typePresetIdx() == 10) {
            String value = gf.train() == null ? "" : gf.train().trim();
            if (!value.isBlank()) {
                java.util.UUID id = null;
                try { id = java.util.UUID.fromString(value); }
                catch (IllegalArgumentException ignored) {
                    var index = com.roften.avilixlogger.compat.backpacked.BackpackIndex.get(sp.getServer());
                    if (index != null) id = index.resolve(value);
                }
                if (id != null) q.backpackId = id;
                else if (value.toUpperCase(java.util.Locale.ROOT).startsWith("BP-") || value.indexOf('-') >= 0)
                    q.backpackId = new java.util.UUID(0, 0);
                else q.backpackNeedle = value;
            }
        }


        // GUI has its own page size; keep chat page size independent.
        q.limit = C2SRequestPagePayload.clampPageSize(pageSize);
        q.debugSource = "gui";
        return q;
    }

    private static java.util.EnumSet<com.roften.avilixlogger.core.ActionType> mapTypePreset(int presetIdx) {
        // 0: ALL
        if (presetIdx <= 0) return null;
        return switch (presetIdx) {
            case 5, 9, 11, 12 -> null; // include mechanism/world events, refine by exact construction source
            case 10 -> com.roften.avilixlogger.core.BackpackIds.types();
            case 1 -> java.util.EnumSet.of(
                    com.roften.avilixlogger.core.ActionType.BLOCK_BREAK,
                    com.roften.avilixlogger.core.ActionType.BLOCK_PLACE,
                    com.roften.avilixlogger.core.ActionType.BLOCK_INTERACT,
                    com.roften.avilixlogger.core.ActionType.BLOCK_USE,
                    com.roften.avilixlogger.core.ActionType.CLAIM_ACTION,
                    com.roften.avilixlogger.core.ActionType.PROTECTION_CHANGE,
                    com.roften.avilixlogger.core.ActionType.MACHINE_STATE_CHANGE,
                    com.roften.avilixlogger.core.ActionType.BLOCK_ENTITY_NBT_CHANGE
            );
            case 2 -> java.util.EnumSet.of(
                    com.roften.avilixlogger.core.ActionType.EXPERIENCE_CHANGE,
                    com.roften.avilixlogger.core.ActionType.MACHINE_CONTENT_CHANGE,
                    com.roften.avilixlogger.core.ActionType.GUI_CHANGE,
                    com.roften.avilixlogger.core.ActionType.CONTAINER_OPEN,
                    com.roften.avilixlogger.core.ActionType.ENTITY_CONTAINER_OPEN,
                    com.roften.avilixlogger.core.ActionType.CONTAINER_PUT,
                    com.roften.avilixlogger.core.ActionType.CONTAINER_TAKE,
                    com.roften.avilixlogger.core.ActionType.ME_PUT,
                    com.roften.avilixlogger.core.ActionType.ME_TAKE,
                    com.roften.avilixlogger.core.ActionType.ME_UPGRADE_CHANGE,
                    com.roften.avilixlogger.core.ActionType.ME_FILTER_CHANGE,
                    com.roften.avilixlogger.core.ActionType.ME_SETTING_CHANGE,
                    com.roften.avilixlogger.core.ActionType.ME_CELL_CHANGE,
                    com.roften.avilixlogger.core.ActionType.ME_CRAFT_REQUEST,
                    com.roften.avilixlogger.core.ActionType.ME_CRAFT_CANCEL,
                    com.roften.avilixlogger.core.ActionType.ME_CRAFT_FINISH,
                    com.roften.avilixlogger.core.ActionType.CORPSE_CONTENT_CHANGE,
                    com.roften.avilixlogger.core.ActionType.BLOCK_ENTITY_NBT_CHANGE,
                    com.roften.avilixlogger.core.ActionType.GUI_OPEN
            );
            case 3 -> java.util.EnumSet.of(
                    com.roften.avilixlogger.core.ActionType.ENTITY_SPAWN,
                    com.roften.avilixlogger.core.ActionType.ENTITY_DEATH,
                    com.roften.avilixlogger.core.ActionType.ENTITY_MOUNT,
                    com.roften.avilixlogger.core.ActionType.ENTITY_DISMOUNT,
                    com.roften.avilixlogger.core.ActionType.ENTITY_INTERACT,
                    com.roften.avilixlogger.core.ActionType.ENTITY_ATTACK,
                    com.roften.avilixlogger.core.ActionType.WEAPON_KILL,
                    com.roften.avilixlogger.core.ActionType.ENTITY_EQUIPMENT_CHANGE,
                    com.roften.avilixlogger.core.ActionType.PARTY_CHANGE,
                    com.roften.avilixlogger.core.ActionType.PROJECTILE_SHOOT,
                    com.roften.avilixlogger.core.ActionType.PROJECTILE_HIT,
                    com.roften.avilixlogger.core.ActionType.PLAYER_DEATH, ActionType.PLAYER_KILL,
                    com.roften.avilixlogger.core.ActionType.PLAYER_DIMENSION_CHANGE,
                    com.roften.avilixlogger.core.ActionType.PLAYER_RESPAWN,
                    com.roften.avilixlogger.core.ActionType.GUI_OPEN
            );
            case 4 -> java.util.EnumSet.of(
                    com.roften.avilixlogger.core.ActionType.ITEM_DROP,
                    com.roften.avilixlogger.core.ActionType.ITEM_PICKUP,
                    com.roften.avilixlogger.core.ActionType.ITEM_CRAFT,
                    com.roften.avilixlogger.core.ActionType.ITEM_TRANSFORM,
                    com.roften.avilixlogger.core.ActionType.ITEM_GIFT,
                    com.roften.avilixlogger.core.ActionType.ITEM_TRADE,
                    com.roften.avilixlogger.core.ActionType.WEAPON_RELOAD,
                    com.roften.avilixlogger.core.ActionType.ITEM_SMELT,
                    com.roften.avilixlogger.core.ActionType.ITEM_USE,
                    com.roften.avilixlogger.core.ActionType.ITEM_USE_START,
                    com.roften.avilixlogger.core.ActionType.ITEM_USE_STOP,
                    com.roften.avilixlogger.core.ActionType.ITEM_CONSUME,
                    com.roften.avilixlogger.core.ActionType.PROJECTILE_SHOOT,
                    com.roften.avilixlogger.core.ActionType.PROJECTILE_HIT
            );
            // Cannon events use their existing marker filtering.
            case 6 -> java.util.EnumSet.of(
                    com.roften.avilixlogger.core.ActionType.BLOCK_PLACE,
                    com.roften.avilixlogger.core.ActionType.BLOCK_INTERACT,
                    com.roften.avilixlogger.core.ActionType.BLOCK_USE,
                    com.roften.avilixlogger.core.ActionType.BLOCK_ENTITY_NBT_CHANGE
            );
            case 7 -> java.util.EnumSet.of(
                    com.roften.avilixlogger.core.ActionType.CHAT_MESSAGE
            );
            case 8 -> java.util.EnumSet.of(
                    // Dedicated plane actions plus old/generic entity rows. The post-filter below
                    // keeps the GUI correct while ClickHouse/feed keeps the scan bounded.
                    com.roften.avilixlogger.core.ActionType.PLANE_PLACE,
                    com.roften.avilixlogger.core.ActionType.PLANE_REMOVE,
                    com.roften.avilixlogger.core.ActionType.PLANE_MOUNT,
                    com.roften.avilixlogger.core.ActionType.PLANE_PICKUP,
                    com.roften.avilixlogger.core.ActionType.ENTITY_OWNER_SET,
                    com.roften.avilixlogger.core.ActionType.ENTITY_SPAWN,
                    com.roften.avilixlogger.core.ActionType.ENTITY_DEATH,
                    com.roften.avilixlogger.core.ActionType.ENTITY_MOUNT,
                    com.roften.avilixlogger.core.ActionType.ENTITY_DISMOUNT,
                    com.roften.avilixlogger.core.ActionType.ENTITY_INTERACT,
                    com.roften.avilixlogger.core.ActionType.ENTITY_ATTACK
            );
            default -> null;
        };
    }

    /**
     * Produces a page similarly to {@link ChatLogPager} but returns components instead of sending to chat.
     */
    private static boolean advanceGuiCursor(LastQueryManager.State state) {
        long cursor = state.nextCursorCandidate();
        if (cursor <= 0 || cursor == state.currentBeforeId()) return false;
        state.cursors.addLast(cursor);
        state.cursorTimes.put(cursor, state.nextCursorTsCandidate);
        return true;
    }

    private static Page buildPage(ServerLevel level, LastQueryManager.State state, boolean aggregated, GuiFilters gf,
                                  int requestedPageSize,
                                  java.util.function.BooleanSupplier cancelled, boolean renderRows) {
        int size = C2SRequestPagePayload.clampPageSize(requestedPageSize);

        LogQuery q = state.baseQuery.copy();
        if (q.sinceTs > q.untilTs) return errorPage(level, state, "Нет записей: проверьте начало и конец периода.");
        if(q.chronological)q.afterId=state.currentBeforeId();else q.beforeId=state.currentBeforeId();
        q.cursorTs=state.currentCursorTs();

        var slice = com.roften.avilixlogger.core.GuiPageLoader.load(LoggerRuntime.storage(level), q, size, aggregated, cancelled,
                candidates -> aggregateForGui(level, candidates, size, false).hasNext);
        List<LogEntry> filtered = slice.entries();
        boolean exhausted = slice.exhausted();

        if (cancelled.getAsBoolean()) return errorPage(level, state, "Запрос заменён новым.");

        boolean hasNext;
        long nextCursorCandidate;
        List<LogRow> rows;
        if (aggregated) {
            // Aggregate ONLY for GUI output. Chat commands remain raw.
            AggregationResult agg = aggregateForGui(level, filtered, size, renderRows);
            hasNext = agg.hasNext || !exhausted;
            nextCursorCandidate = agg.nextCursorCandidate;
            rows = agg.rows;
        } else {
            int count = Math.min(size, filtered.size());
            hasNext = filtered.size() > size || !exhausted;
            nextCursorCandidate = count == 0 ? 0 : filtered.get(count - 1).id;
            if (renderRows) {
                var visible = new ArrayList<LogRow>(count);
                for (int i = 0; i < count; i++) visible.add(singleRow(level, filtered.get(i)));
                rows = visible;
            } else rows = List.of();
        }

        if (nextCursorCandidate == 0) hasNext = false;

        state.nextCursorCandidate = nextCursorCandidate;
        state.nextCursorTsCandidate = 0;
        for(var entry:filtered)if(entry.id==nextCursorCandidate){state.nextCursorTsCandidate=entry.ts;break;}
        state.hasNext = hasNext;

        boolean hasPrev = state.cursors.size() > 1;

        List<com.roften.avilixlogger.net.LogRow> outRows = new ArrayList<>();
        if (!renderRows) return new Page(state.title, state.pageIndex(), hasPrev, hasNext, List.of());
        if (rows.isEmpty()) {
            Component empty = Component.literal("Нет записей.");
            outRows.add(new com.roften.avilixlogger.net.LogRow(0L, level.dimension().location().toString(), 0, 0, 0, empty, false, new long[0]));
        } else {
            outRows.addAll(rows);
        }

        return new Page(state.title == null ? "Логи" : state.title, state.pageIndex(), hasPrev, hasNext, outRows);
    }

    private static String normalizeFilterNeedle(String s) {
        if (s == null) return "";
        String out = s.trim().toLowerCase(java.util.Locale.ROOT);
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
        String extracted = extractResourceLikeId(out);
        return extracted.isBlank() ? out : extracted;
    }

    private static String extractResourceLikeId(String s) {
        if (s == null || s.isBlank()) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([a-z0-9_.-]+:[a-z0-9_./-]+)")
                .matcher(s.toLowerCase(java.util.Locale.ROOT));
        return m.find() ? m.group(1) : "";
    }

    private static boolean hasGuiPermission(ServerPlayer sp) {
        if (sp == null || !AuthCoreBridge.isAuthorized(sp.getServer())) return false;
        try {
            return com.roften.avilixlogger.core.PermissionUtil.has(sp.createCommandSourceStack(), "avilixlogger.gui", 2);
        } catch (Throwable t) {
            return sp.hasPermissions(2);
        }
    }

    private static boolean hasAdminPermission(ServerPlayer sp) {
        if (sp == null || !AuthCoreBridge.isAuthorized(sp.getServer())) return false;
        try {
            return com.roften.avilixlogger.core.PermissionUtil.has(sp.createCommandSourceStack(), "avilixlogger.command.admin", 2);
        } catch (Throwable t) {
            return sp.hasPermissions(2);
        }
    }

    private static List<LogEntry> fetchByIdsBestEffort(ServerLevel level, long anchorId, long[] ids) {
        if (level == null) return List.of();
        var q = new LogQuery(); q.dim="*"; q.untilTs=Long.MAX_VALUE; q.requireDetails=true;
        if(ids==null || ids.length==0){ q.exactId=anchorId;q.limit=1; }
        else { q.exactIds=java.util.Arrays.stream(ids).filter(id->id>0).distinct().limit(2000).toArray();q.limit=q.exactIds.length; }
        if(q.limit<=0)return List.of();
        List<LogEntry> got=LoggerRuntime.storage(level).queryReverse(q);
        if(got==null||got.isEmpty()){q.requireDetails=false;got=LoggerRuntime.storage(level).queryReverse(q);}
        if(got==null)return List.of();
        return got.stream().filter(row->q.exactIds==null?row.id==q.exactId:java.util.Arrays.stream(q.exactIds).anyMatch(id->id==row.id)).toList();
    }

    private static List<Component> buildRawLines(ServerLevel level, long entryId, long[] rawIds) {
        List<LogEntry> es = fetchByIdsBestEffort(level, entryId, rawIds);
        if (es.isEmpty()) return List.of(Component.literal("(нет данных)").withStyle(net.minecraft.ChatFormatting.DARK_GRAY));
        List<Component> out = new ArrayList<>(es.size());
        for (LogEntry e : es) {
            out.add(com.roften.avilixlogger.core.LogText.toChatLine(level, e));
        }
        return List.copyOf(out);
    }

    private static LogRow singleRow(ServerLevel level, LogEntry entry) {
        return new LogRow(entry.id, entry.dim, entry.x, entry.y, entry.z,
                com.roften.avilixlogger.core.LogText.toChatLine(level, entry), false,
                new long[]{entry.id}, List.of(), entry.type,
                GuiEventVisibility.modOrigin(entry.source), GuiEventVisibility.systemOrigin(entry.source));
    }

    private static List<Component> buildDetailsLines(ServerLevel level, long entryId, long[] rawIds) {
        List<LogEntry> es = fetchByIdsBestEffort(level, entryId, rawIds);
        if (es.isEmpty()) return List.of(Component.literal("(нет данных)").withStyle(net.minecraft.ChatFormatting.DARK_GRAY));

        // If this is a burst (multiple events), include a small timeline section for clarity.
        List<LogEntry> chronological = null;
        if (es.size() > 1) {
            chronological = new ArrayList<>(es);
            chronological.sort(java.util.Comparator.comparingLong(a -> a.ts));
        }

        // If it's a container burst: summarize put/take.
        boolean hasContainer = false;
        java.util.LinkedHashMap<String, ItemAgg> put = new java.util.LinkedHashMap<>();
        java.util.LinkedHashMap<String, ItemAgg> take = new java.util.LinkedHashMap<>();
        for (LogEntry e : es) {
            if (e.type == com.roften.avilixlogger.core.ActionType.CONTAINER_PUT || e.type == com.roften.avilixlogger.core.ActionType.CONTAINER_TAKE) {
                hasContainer = true;
                int c = Math.max(1, e.count);
                String key = safeItemKey(e.itemStackNbt);
                Component name = safeItemComponent(level, e.itemStackNbt);
                if (e.type == com.roften.avilixlogger.core.ActionType.CONTAINER_PUT) addAgg(put, key, name, c);
                else addAgg(take, key, name, c);
            }
        }

        // If a single entry with BE snapshots, compute NBT diff.
        LogEntry first = es.get(0);
        List<Component> out = new ArrayList<>();
        out.add(Component.literal(chronological == null ? "Запись #" + first.id : "Событий в группе · " + es.size())
                .withStyle(net.minecraft.ChatFormatting.GOLD));
        if (chronological == null) out.add(com.roften.avilixlogger.core.LogText.toChatLine(level, first));
        out.addAll(com.roften.avilixlogger.core.DeathLogDetails.describe(first));
        out.addAll(com.roften.avilixlogger.core.WeaponCombatTrace.describe(first));
        out.addAll(com.roften.avilixlogger.core.SignLogDetails.describe(level,first));
        out.addAll(com.roften.avilixlogger.core.Ae2TransferDetails.describe(first));
        out.addAll(com.roften.avilixlogger.core.Ae2ConfigurationDetails.describe(first));
        out.addAll(com.roften.avilixlogger.core.Ae2CraftingDetails.describe(first));
        out.addAll(com.roften.avilixlogger.compat.supplementaries.SupplementariesTextAudit.describe(level,first));

        if (chronological != null) {
            out.add(Component.literal("Хронология").withStyle(net.minecraft.ChatFormatting.YELLOW));
            long t0 = chronological.get(0).ts;
            int limit = Math.min(120, chronological.size());
            for (int i = 0; i < limit; i++) {
                LogEntry e = chronological.get(i);
                double dt = (e.ts - t0) / 1000.0;
                String stamp = String.format(java.util.Locale.ROOT, "t+%.1fs ", dt);
                Component shortLine = com.roften.avilixlogger.core.LogText.toChatLine(level, e).copy().withStyle(net.minecraft.ChatFormatting.GRAY);
                out.add(Component.literal(stamp).withStyle(net.minecraft.ChatFormatting.DARK_GRAY).append(shortLine));
            }
            if (chronological.size() > limit) {
                out.add(Component.literal("… +" + (chronological.size() - limit) + " событий").withStyle(net.minecraft.ChatFormatting.DARK_GRAY));
            }
            out.add(Component.literal(" "));
        }

        if (com.roften.avilixlogger.core.BackpackIds.fromSource(first.source) != null) {
            try {
                var info = com.google.gson.JsonParser.parseString(first.extra).getAsJsonObject();
                for (String key : new String[]{"shortId", "owner", "holder", "state", "location", "reason", "slot"})
                    if (info.has(key)) out.add(Component.literal(key + ": " + info.get(key).getAsString()));
            } catch (RuntimeException ignored) {}
            if (first.beBefore != null && first.beAfter != null) {
                var before = com.roften.avilixlogger.core.NbtSerde.fromSnbt(first.beBefore);
                var after = com.roften.avilixlogger.core.NbtSerde.fromSnbt(first.beAfter);
                if (before != null && after != null) {
                    var a = before.getCompound("components"); var b = after.getCompound("components");
                    java.util.Set<String> keys = new java.util.TreeSet<>(a.getAllKeys()); keys.addAll(b.getAllKeys());
                    for (String key : keys) if (!java.util.Objects.equals(a.get(key), b.get(key))) {
                        String old = java.util.Objects.toString(a.get(key), "∅"); String value = java.util.Objects.toString(b.get(key), "∅");
                        out.add(Component.literal(key + ": " + (old.length()>512?old.substring(0,512)+"…":old) + " → " + (value.length()>512?value.substring(0,512)+"…":value)));
                    }
                }
            }
        }

        var constructionKind = com.roften.avilixlogger.core.CreateContraptionKind.fromSource(first.source);
        if (constructionKind != com.roften.avilixlogger.core.CreateContraptionKind.UNKNOWN) {
            out.add(Component.literal("Тип конструкции: " + constructionKind.label()));
            var constructionId = com.roften.avilixlogger.core.CreateContraptionKind.id(first.source);
            if (constructionId != null) out.add(Component.literal("ID конструкции: " + constructionId));
            var mechanism = com.roften.avilixlogger.core.CreateMechanismContext.description(first.source);
            if (mechanism != null) out.add(Component.literal("Механизм (блок и локальная позиция): " + mechanism));
        }
        var deployerDetails=com.roften.avilixlogger.core.CreateDeployerDetails.describe(level,first);
        if(!deployerDetails.isEmpty()){out.addAll(deployerDetails);return List.copyOf(out);}
        out.addAll(com.roften.avilixlogger.core.BlockChangeDetails.describe(first));
        out.addAll(com.roften.avilixlogger.core.ItemTransactionAudit.describe(first));
        var modDetails=com.roften.avilixlogger.core.ModAuditDetails.describe(first);
        if(!modDetails.isEmpty()){out.addAll(modDetails);return List.copyOf(out);}
        var cartDetails=com.roften.avilixlogger.core.CartLogDetails.describe(level,first);
        if(!cartDetails.isEmpty()){out.addAll(cartDetails);return List.copyOf(out);}
        if(first.entityUuid!=null||first.entityName!=null){
            out.add(Component.literal("Цель: ").append(com.roften.avilixlogger.core.EntityLogIdentity.label(first)));
            if(first.entityUuid!=null)out.add(Component.literal("UUID цели: "+first.entityUuid));
        }

        if (hasContainer) {
            out.add(Component.literal("Изменения контейнера:").withStyle(net.minecraft.ChatFormatting.YELLOW));
            appendSignedList(out, "+ ", put, net.minecraft.ChatFormatting.GREEN);
            appendSignedList(out, "- ", take, net.minecraft.ChatFormatting.RED);
            return List.copyOf(out);
        }

        // If strict slot snapshots exist on the primary entry, build diff from them.
        if (first.containerSlotsBefore != null && first.containerSlotsAfter != null
                && !first.containerSlotsBefore.isBlank() && !first.containerSlotsAfter.isBlank()) {
            var agg = com.roften.avilixlogger.core.ContainerSlotDiffUtil.diffAggregated(first.containerSlotsBefore, first.containerSlotsAfter, level.registryAccess());
            if (agg != null && !agg.isEmpty()) {
                out.add(Component.literal("Изменения контейнера:").withStyle(net.minecraft.ChatFormatting.YELLOW));
                java.util.LinkedHashMap<String, ItemAgg> put2 = new java.util.LinkedHashMap<>();
                java.util.LinkedHashMap<String, ItemAgg> take2 = new java.util.LinkedHashMap<>();
                for (var ent : agg.entrySet()) {
                    int delta = ent.getValue();
                    if (delta == 0) continue;
                    String key = safeItemKey(ent.getKey());
                    Component nm = safeItemComponent(level, ent.getKey());
                    if (delta > 0) addAgg(put2, key, nm, delta);
                    else addAgg(take2, key, nm, Math.abs(delta));
                }
                appendSignedList(out, "+ ", put2, net.minecraft.ChatFormatting.GREEN);
                appendSignedList(out, "- ", take2, net.minecraft.ChatFormatting.RED);
                return List.copyOf(out);
            }
        }

        if (first.beBefore != null && first.beAfter != null && !first.beBefore.isBlank() && !first.beAfter.isBlank()) {
            var deltas = com.roften.avilixlogger.core.InventoryDiffUtil.diff(first.beBefore, first.beAfter, level.registryAccess());
            if (!deltas.isEmpty()) {
                out.add(Component.literal("Diff контейнера (NBT):").withStyle(net.minecraft.ChatFormatting.YELLOW));
                int shown = 0;
                for (var d : deltas) {
                    int dc = d.deltaCount();
                    String name = (d.representative() == null || d.representative().isEmpty()) ? "?" : d.representative().getHoverName().getString();
                    Component ln = Component.literal((dc > 0 ? "+" : "") + dc + " " + name)
                            .withStyle(dc > 0 ? net.minecraft.ChatFormatting.GREEN : net.minecraft.ChatFormatting.RED);
                    out.add(ln);
                    if (++shown >= 200) break;
                }
                return List.copyOf(out);
            }
        }

        // Fallback: show the raw single line as details.
        out.add(com.roften.avilixlogger.core.LogText.toChatLine(level, first).copy().withStyle(net.minecraft.ChatFormatting.GRAY));
        return List.copyOf(out);
    }

    private static List<Component> buildJsonLines(ServerLevel level, long entryId) {
        if (level == null) return List.of(Component.literal("{}").withStyle(net.minecraft.ChatFormatting.GRAY));
        LogQuery q = new LogQuery();
        q.dim = "*";q.untilTs=Long.MAX_VALUE;
        q.exactId = entryId;
        q.limit = 1;
        q.requireDetails = true;
        List<LogEntry> got = LoggerRuntime.storage(level).queryReverse(q);
        if (got == null || got.isEmpty()) {
            q.requireDetails = false;
            got = LoggerRuntime.storage(level).queryReverse(q);
        }
        if (got == null) got = List.of();
        LogEntry target = null;
        for (LogEntry e : got) if (e.id == entryId) { target = e; break; }
        if (target == null) return List.of(Component.literal("{}").withStyle(net.minecraft.ChatFormatting.GRAY));

        java.util.LinkedHashMap<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("id", target.id);
        m.put("ts", target.ts);
        m.put("dim", target.dim);
        m.put("x", target.x);
        m.put("y", target.y);
        m.put("z", target.z);
        m.put("type", String.valueOf(target.type));
        m.put("actorUuid", target.actorUuid == null ? null : target.actorUuid.toString());
        m.put("actorName", target.actorName);
        // Target fields are not part of LogEntry in this project; keep entity info instead.
        m.put("entityType", target.entityType);
        m.put("entityName", target.entityName);
        m.put("entityUuid", target.entityUuid == null ? null : target.entityUuid.toString());
        m.put("count", target.count);
        m.put("blockBefore", target.blockBefore);
        m.put("blockAfter", target.blockAfter);
        m.put("itemStackNbt", target.itemStackNbt);
        m.put("extra", target.extra);
        m.put("beBefore", target.beBefore);
        m.put("beAfter", target.beAfter);

        String json = com.roften.avilixlogger.core.GzipJson.GSON.toJson(m);
        // One bounded component; never disconnect the player with an oversized JSON export.
        Component result=Component.literal(json).withStyle(net.minecraft.ChatFormatting.GRAY);
        if(Component.Serializer.toJson(result,level.registryAccess()).length()>S2CLogDetailsPayload.JSON_MAX_CHARS)
            return List.of(Component.literal("JSON этой записи превышает размер экспорта. Восстановление штуковины из серверного снимка доступно отдельно.").withStyle(net.minecraft.ChatFormatting.RED));
        return List.of(result);
    }

    private static void appendSignedList(List<Component> out, String prefix, java.util.LinkedHashMap<String, ItemAgg> map, net.minecraft.ChatFormatting color) {
        if (map == null || map.isEmpty()) return;
        // sort by count desc
        java.util.List<ItemAgg> list = new java.util.ArrayList<>(map.values());
        list.sort((a, b) -> Integer.compare(b.count, a.count));
        for (var it : list) {
            out.add(Component.literal(prefix).withStyle(color)
                    .append(it.name.copy().withStyle(color))
                    .append(Component.literal(" x" + it.count).withStyle(color)));
        }
    }

    private static final class ItemAgg {
        final Component name;
        int count;
        ItemAgg(Component name, int count) {
            this.name = name;
            this.count = count;
        }
    }

    private static void addAgg(java.util.LinkedHashMap<String, ItemAgg> map, String key, Component name, int count) {
        if (map == null) return;
        if (key == null || key.isBlank()) key = "?";
        ItemAgg agg = map.get(key);
        if (agg == null) map.put(key, new ItemAgg(name == null ? Component.literal("?") : name, count));
        else agg.count += count;
    }

    /** Stable aggregation key for itemStackNbt. */
    private static String safeItemKey(String itemSnbtOrId) {
        if (itemSnbtOrId == null) return "?";
        String s = itemSnbtOrId.trim();
        if (s.isEmpty()) return "?";

        // Plain registry id
        if (!s.startsWith("{") && s.contains(":")) return s;

        // Extract id from SNBT (supports both " and ' quoting, and even unquoted forms).
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\\bid\\s*:\\s*(?:\\\"|')?([a-z0-9_.-]+:[a-z0-9_./-]+)", java.util.regex.Pattern.CASE_INSENSITIVE)
                    .matcher(s);
            if (m.find()) {
                String id = m.group(1);
                // keep NBT variants separate (avoid collapsing differently-tagged items)
                if (s.contains("tag:") || s.contains("components:")) id += "#" + Integer.toHexString(s.hashCode());
                return id;
            }
        } catch (Throwable ignored) {
        }

        return s;
    }

    /**
     * Returns a translatable component when possible (so client language applies).
     * Accepts either full ItemStack SNBT or a plain item id (minecraft:stone).
     */
    private static Component safeItemComponent(ServerLevel level, String itemSnbtOrId) {
        try {
            if (itemSnbtOrId == null || itemSnbtOrId.isBlank()) return Component.literal("?");
            String s = itemSnbtOrId.trim();

            // Plain id
            if (!s.startsWith("{") && s.contains(":")) {
                var rl = net.minecraft.resources.ResourceLocation.tryParse(s);
                if (rl != null) {
                    var it = net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(rl).orElse(null);
                    if (it != null) return Component.translatable(it.getDescriptionId());
                }
                return Component.literal(s);
            }

            // Full SNBT
            net.minecraft.world.item.ItemStack st = com.roften.avilixlogger.core.NbtSerde.readItemStack(s, level.registryAccess());
            if (st != null && !st.isEmpty()) return st.getHoverName().copy();

            // Last resort: try to extract id from SNBT (supports both " and ' quoting, and unquoted forms).
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\\bid\\s*:\\s*(?:\\\"|')?([a-z0-9_.-]+:[a-z0-9_./-]+)", java.util.regex.Pattern.CASE_INSENSITIVE)
                    .matcher(s);
            if (m.find()) {
                String id = m.group(1);
                var rl = net.minecraft.resources.ResourceLocation.tryParse(id);
                if (rl != null) {
                    var it = net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(rl).orElse(null);
                    if (it != null) return Component.translatable(it.getDescriptionId());
                }
                return Component.literal(id);
            }
            return Component.literal("?");
        } catch (Throwable t) {
            return Component.literal("?");
        }
    }

    // -------- GUI-only aggregation --------

    private static final long GUI_BURST_WINDOW_MS = 1200L;
    private static final long GUI_BURST_MAX_MS = 5000L;
    private static final int GUI_INLINE_TOP_N = 5;

    private static AggregationResult aggregateForGui(ServerLevel level, List<LogEntry> in, int pageSize, boolean renderRows) {
        if (in == null || in.isEmpty()) {
            return new AggregationResult(List.of(), false, 0L);
        }

        List<LogRow> out = renderRows ? new ArrayList<>(pageSize) : List.of();
        int count = 0;

        Burst burst = null;
        long nextCursorCandidate = 0L;
        boolean hasNext = false;

        for (int i = 0; i < in.size(); i++) {
            LogEntry e = in.get(i);
            BurstKey key = BurstKey.of(level, e);

            if (burst != null && (key == null || !burst.canAccept(e, key))) {
                if (renderRows) out.add(burst.toRow(level));
                nextCursorCandidate = burst.lastId();
                burst = null;
                if (++count == pageSize) {
                    hasNext = true;
                    break;
                }
            }

            if (key == null) {
                if (renderRows) out.add(singleRow(level, e));
                nextCursorCandidate = e.id;
                if (++count == pageSize) {
                    hasNext = i + 1 < in.size();
                    break;
                }
            } else if (burst == null) {
                burst = new Burst(key, e);
            } else {
                burst.add(e);
            }
        }

        if (count < pageSize && burst != null) {
            if (renderRows) out.add(burst.toRow(level));
            nextCursorCandidate = burst.lastId();
        }

        return new AggregationResult(List.copyOf(out), hasNext, nextCursorCandidate);
    }

    private record AggregationResult(List<com.roften.avilixlogger.net.LogRow> rows, boolean hasNext, long nextCursorCandidate) {}

    private enum BurstKind {
        CONTAINER,
        ITEM,
        BLOCK,
        SYSTEM,
    }

    private record BurstKey(BurstKind kind, String dim, java.util.UUID actor, int kx, int kz, com.roften.avilixlogger.core.ActionType type, String itemOrBlockKey) {
        static BurstKey of(ServerLevel level, LogEntry e) {
            if (e == null || e.type == null) return null;
            String dim = e.dim == null ? "" : e.dim;

            // Non-player events are aggregated only when their visible rows are exactly equal
            // after removing the timestamp. Because aggregateForGui walks in display order and
            // flushes on every different key, only consecutive identical system/mod rows merge.
            if (e.actorUuid == null) {
                String visible = com.roften.avilixlogger.core.LogText.toChatLine(level, e).getString();
                return new BurstKey(BurstKind.SYSTEM, dim, null, 0, 0, e.type, withoutTimestamp(visible));
            }

            // Container: merge PUT+TAKE into one burst for the same container.
            if (e.type == com.roften.avilixlogger.core.ActionType.CONTAINER_PUT || e.type == com.roften.avilixlogger.core.ActionType.CONTAINER_TAKE) {
                return new BurstKey(BurstKind.CONTAINER, dim, e.actorUuid, e.x, e.z, e.type, null);
            }

            // Items
            if (e.type == com.roften.avilixlogger.core.ActionType.ITEM_DROP || e.type == com.roften.avilixlogger.core.ActionType.ITEM_PICKUP) {
                String key = e.itemStackNbt == null ? "" : e.itemStackNbt;
                int cx = e.x >> 4;
                int cz = e.z >> 4;
                return new BurstKey(BurstKind.ITEM, dim, e.actorUuid, cx, cz, e.type, key);
            }

            // State-only rows have a distinct label and must not merge with placements.
            if (BlockChangeDetails.isStateOnlyPlacement(e)) return null;
            // Blocks
            if (e.type == com.roften.avilixlogger.core.ActionType.BLOCK_BREAK || e.type == com.roften.avilixlogger.core.ActionType.BLOCK_PLACE) {
                String key = (e.type == com.roften.avilixlogger.core.ActionType.BLOCK_PLACE) ? (e.blockAfter == null ? "" : e.blockAfter)
                        : (e.blockBefore == null ? "" : e.blockBefore);
                int cx = e.x >> 4;
                int cz = e.z >> 4;
                return new BurstKey(BurstKind.BLOCK, dim, e.actorUuid, cx, cz, e.type, key);
            }

            return null;
        }

        private static String withoutTimestamp(String visible) {
            if (visible == null) return "";
            if (visible.startsWith("[")) {
                int end = visible.indexOf("] ");
                if (end > 0 && end < 32) return visible.substring(end + 2);
            }
            return visible;
        }
    }

    private static final class Burst {
        private final BurstKey key;
        private final List<LogEntry> events = new ArrayList<>();
        private long newestTs;
        private long oldestTs;

        Burst(BurstKey key, LogEntry first) {
            this.key = key;
            add(first);
        }

        boolean canAccept(LogEntry e, BurstKey k) {
            if (e == null || k == null) return false;
            // Must match aggregation key.
            if (!k.equals(this.key)) return false;
            long last = events.getLast().ts;
            long earliest = Math.min(oldestTs, e.ts);
            long latest = Math.max(newestTs, e.ts);
            return Math.abs(last - e.ts) <= GUI_BURST_WINDOW_MS && latest - earliest <= GUI_BURST_MAX_MS;
        }

        void add(LogEntry e) {
            if (e == null) return;
            events.add(e);
            if (events.size() == 1) {
                newestTs = oldestTs = e.ts;
            } else {
                oldestTs = Math.min(oldestTs, e.ts);
                newestTs = Math.max(newestTs, e.ts);
            }
        }

        long lastId() { return events.getLast().id; }

        com.roften.avilixlogger.net.LogRow toRow(ServerLevel level) {
            if (events.size() == 1) {
                LogEntry e = events.get(0);
                return singleRow(level, e);
            }

            LogEntry first = events.get(0);
            String actor = (first.actorName != null && !first.actorName.isBlank()) ? first.actorName : "?";
            long durMs = Math.max(0L, newestTs - oldestTs);
            String dur = String.format(java.util.Locale.ROOT, "%.1fs", durMs / 1000.0);

            net.minecraft.network.chat.MutableComponent line;

            switch (key.kind) {
                case SYSTEM -> {
                    line = com.roften.avilixlogger.core.LogText.toChatLine(level, first).copy()
                            .append(Component.literal(" [x" + events.size() + "]")
                                    .withStyle(net.minecraft.ChatFormatting.GOLD));
                }
                case ITEM -> {
                    int total = 0;
                    java.util.LinkedHashMap<String, ItemAgg> top = new java.util.LinkedHashMap<>();
                    for (LogEntry e : events) {
                        total += Math.max(1, e.count);
                        int c = Math.max(1, e.count);
                        addAgg(top, safeItemKey(e.itemStackNbt), safeItemComponent(level, e.itemStackNbt), c);
                    }
                    String verb = (key.type == com.roften.avilixlogger.core.ActionType.ITEM_DROP) ? "выбросил" : "подобрал";
                    line = Component.literal(actor + " " + verb + " x" + total + " (" + dur + ") ");
                    line = line.append(Component.literal("[")
                            .append(Component.empty().append(summarizeTop(top, GUI_INLINE_TOP_N))
                                    .withStyle(style -> style.withColor(net.minecraft.ChatFormatting.GRAY)))
                            .append(Component.literal("]").withStyle(style -> style.withColor(net.minecraft.ChatFormatting.GRAY))));
                }
                case BLOCK -> {
                    int total = events.size();
                    String verb = (key.type == com.roften.avilixlogger.core.ActionType.BLOCK_PLACE) ? "поставил" : "сломал";
                    String block = safeBlockName(level, key.itemOrBlockKey);
                    line = Component.literal(actor + " " + verb + " x" + total + " " + block + " (" + dur + ")");
                }
                case CONTAINER -> {
                    java.util.LinkedHashMap<String, ItemAgg> put = new java.util.LinkedHashMap<>();
                    java.util.LinkedHashMap<String, ItemAgg> take = new java.util.LinkedHashMap<>();
                    for (LogEntry e : events) {
                        int c = Math.max(1, e.count);
                        if (e.type == com.roften.avilixlogger.core.ActionType.CONTAINER_PUT) {
                            addAgg(put, safeItemKey(e.itemStackNbt), safeItemComponent(level, e.itemStackNbt), c);
                        } else if (e.type == com.roften.avilixlogger.core.ActionType.CONTAINER_TAKE) {
                            addAgg(take, safeItemKey(e.itemStackNbt), safeItemComponent(level, e.itemStackNbt), c);
                        }
                    }
                    net.minecraft.network.chat.MutableComponent both = Component.empty();
                    if (!put.isEmpty()) {
                        both.append(Component.literal("+").withStyle(style -> style.withColor(net.minecraft.ChatFormatting.GREEN)));
                        both.append(Component.empty().append(summarizeTop(put, GUI_INLINE_TOP_N))
                                .withStyle(style -> style.withColor(net.minecraft.ChatFormatting.GRAY)));
                    }
                    if (!put.isEmpty() && !take.isEmpty()) both.append(Component.literal(", ").withStyle(style -> style.withColor(net.minecraft.ChatFormatting.GRAY)));
                    if (!take.isEmpty()) {
                        both.append(Component.literal("-").withStyle(style -> style.withColor(net.minecraft.ChatFormatting.RED)));
                        both.append(Component.empty().append(summarizeTop(take, GUI_INLINE_TOP_N))
                                .withStyle(style -> style.withColor(net.minecraft.ChatFormatting.GRAY)));
                    }

                    line = Component.literal(actor + " изменил контейнер (" + dur + ") ")
                            .append(Component.literal("[").withStyle(style -> style.withColor(net.minecraft.ChatFormatting.GRAY)))
                            .append(both)
                            .append(Component.literal("]").withStyle(style -> style.withColor(net.minecraft.ChatFormatting.GRAY)));
                }
                default -> {
                    line = Component.literal(actor + " сделал x" + events.size() + " (" + dur + ")");
                }
            }

            if (key.kind != BurstKind.SYSTEM) line = LogText.timePrefix(first.ts).append(line);

            ActionType commonAction = first.type;
            String commonMod = GuiEventVisibility.modOrigin(first.source);
            String commonSource = GuiEventVisibility.systemOrigin(first.source);
            long[] rawIds = new long[events.size()];
            List<Component> groupedLines = new ArrayList<>(events.size());
            for (int i = 0; i < events.size(); i++) {
                LogEntry event = events.get(i);
                if (commonAction != event.type) commonAction = null;
                if (!commonMod.isEmpty() && !commonMod.equals(GuiEventVisibility.modOrigin(event.source))) commonMod = "";
                if (!commonSource.isEmpty() && !commonSource.equals(event.source)) commonSource = "";
                rawIds[i] = event.id;
                groupedLines.add(com.roften.avilixlogger.core.LogText.toChatLine(level, event));
            }
            return new com.roften.avilixlogger.net.LogRow(
                    first.id, first.dim, first.x, first.y, first.z, line, true, rawIds, groupedLines, commonAction, commonMod, commonSource);
        }

        private static String safeBlockName(ServerLevel level, String blockStateSnbtOrId) {
            try {
                if (blockStateSnbtOrId == null || blockStateSnbtOrId.isBlank()) return "?";
                // Try to extract Name:"minecraft:stone" from BlockState SNBT.
                String s = blockStateSnbtOrId;
                int idx = s.indexOf("Name:\\\"");
                if (idx >= 0) {
                    int q1 = s.indexOf('"', idx + 5);
                    if (q1 >= 0) {
                        int q2 = s.indexOf('"', q1 + 1);
                        if (q2 > q1) {
                            return s.substring(q1 + 1, q2);
                        }
                    }
                }
                // Fallback: already an id.
                return s.length() > 64 ? s.substring(0, 64) : s;
            } catch (Throwable t) {
                return "?";
            }
        }

        private static Component summarizeTop(java.util.LinkedHashMap<String, ItemAgg> map, int topN) {
            if (map.isEmpty()) return Component.empty();
            java.util.List<ItemAgg> list = new java.util.ArrayList<>(map.values());
            list.sort((a, b) -> Integer.compare(b.count, a.count));
            net.minecraft.network.chat.MutableComponent out = Component.empty();
            int shown = 0;
            int rest = 0;
            for (int i = 0; i < list.size(); i++) {
                ItemAgg it = list.get(i);
                if (shown < topN) {
                    if (shown > 0) out.append(Component.literal(", "));
                    out.append(it.name.copy());
                    out.append(Component.literal(" x" + it.count));
                    shown++;
                } else {
                    rest++;
                }
            }
            if (rest > 0) {
                out.append(Component.literal(" +" + rest + " видов"));
            }
            return out;
        }
    }

    private record Page(String title, int pageIndex, boolean hasPrev, boolean hasNext, List<com.roften.avilixlogger.net.LogRow> rows) {}
}
