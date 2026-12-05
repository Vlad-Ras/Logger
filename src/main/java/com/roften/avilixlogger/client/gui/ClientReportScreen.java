package com.roften.avilixlogger.client.gui;

import com.roften.avilixlogger.net.ClientLauncherInfo;

import com.roften.avilixlogger.net.ClientReportViewPayloads;
import com.roften.avilixlogger.net.ClientReportViewPayloads.Action;
import com.roften.avilixlogger.net.ClientReportViewPayloads.View;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.PacketDistributor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;

final class ClientReportScreen extends LoggerScreen {
    private enum Tab {
        OVERVIEW("Сводка"), MODS("Моды"), PACKS("Ресурс-паки"), COMMANDS("Команды"), HISTORY("История");
        private final String label;
        Tab(String label) { this.label = label; }
    }

    private static final int LINE_HEIGHT = 12;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd.MM.uuuu HH:mm:ss XXX");
    private static long sequence;
    private final Screen parent;
    private final boolean historySupported;
    private final WrappedLogText layout = new WrappedLogText();
    private final List<Button> tabs = new ArrayList<>();
    private Tab tab = Tab.OVERVIEW;
    private String nickname = "";
    private String status = "Введите ник игрока и выберите действие.";
    private String commandStatus = "Серверные команды из журнала за последние 24 часа.";
    private List<Component> lines = List.of();
    private View snapshot;
    private List<String> commands = List.of();
    private long reportRequest;
    private long previewRequest;
    private long commandsRequest;
    private boolean commandsLoaded;
    private long historyRequest;
    private int historyPage = 1, historyPages = 1;
    private boolean historyLoaded;
    private String historyStatus = "";
    private List<String> historyRows = List.of();
    private Button previousHistory, nextHistory;
    private net.minecraft.client.gui.components.EditBox inventorySearch;
    private String modSearch = "", packSearch = "";
    private Button acquireButton, freshButton, cachedButton, copyButton, exportButton;
    private boolean exportPending;
    private String exportStatus = "";
    private int left, paneWidth, scroll;

    ClientReportScreen(Screen parent) {
        this(parent, historyAvailable());
    }

    ClientReportScreen(Screen parent, boolean historySupported) {
        super(Component.literal("Отчёты о клиентах"));
        this.parent = parent;
        this.historySupported = historySupported;
    }

    static boolean available() {
        var connection = Minecraft.getInstance().getConnection();
        if (connection == null || !connection.hasChannel(ClientReportViewPayloads.Query.TYPE)
                || !connection.hasChannel(ClientReportViewPayloads.View.TYPE)) return false;
        var log = connection.getCommands().getRoot().getChild("log");
        return log != null && log.getChild("client-report") != null && log.getChild("client-report-cache") != null;
    }

    @Override protected void init() {
        paneWidth = Math.min(450, width - 20);
        left = (width - paneWidth) / 2;
        int gap = 5;
        int part = (paneWidth - 2 * gap) / 3;
        var input = addRenderableWidget(new LoggerGuiWidgets.ScaledEditBox(font, left, 32, paneWidth, 20,
                Component.literal("Ник игрока"), this::scale));
        input.setHint(Component.literal("Ник Minecraft"));
        input.setMaxLength(16);
        input.setValue(nickname);
        input.setResponder(this::changeName);
        setInitialFocus(input);

        acquireButton = button("Запрос отчёта", left, 59, part, () -> send(Action.ACQUIRE));
        acquireButton.setTooltip(Tooltip.create(Component.literal("Запросить отчёт текущего входа или открыть последний сохранённый отчёт.")));
        cachedButton = button("Открыть сохранённый", left + part + gap, 59, part, () -> send(Action.CACHED));
        cachedButton.setTooltip(Tooltip.create(Component.literal("Открыть последний сохранённый отчёт, даже если игрок офлайн.")));
        freshButton = button("Обновить (онлайн)", left + 2 * (part + gap), 59, paneWidth - 2 * (part + gap), () -> send(Action.REQUEST));
        freshButton.setTooltip(Tooltip.create(Component.literal("Заново собрать отчёт, если игрок сейчас в сети. Ранее сохранённый отчёт остаётся на экране.")));

        tabs.clear();
        int tabCount = historySupported ? Tab.values().length : Tab.COMMANDS.ordinal() + 1;
        int tabWidth = (paneWidth - (tabCount - 1) * gap) / tabCount;
        for (int i = 0; i < tabCount; i++) {
            Tab value = Tab.values()[i];
            int x = left + i * (tabWidth + gap);
            tabs.add(button(value.label, x, 86, i == tabCount - 1 ? left + paneWidth - x : tabWidth,
                    () -> openTab(value)));
        }
        int historyWidth = (paneWidth - gap) / 2;
        previousHistory = button("← Предыдущая", left, 112, historyWidth, () -> sendHistory(historyPage - 1));
        nextHistory = button("Следующая →", left + historyWidth + gap, 112, paneWidth - historyWidth - gap,
                () -> sendHistory(historyPage + 1));
        inventorySearch = addRenderableWidget(new LoggerGuiWidgets.ScaledEditBox(font, left, 112, paneWidth, 20,
                Component.literal("Поиск по имени, ID или SHA-256"), this::scale));
        inventorySearch.setMaxLength(128);
        inventorySearch.setHint(Component.literal("Название, ID или SHA-256"));
        inventorySearch.setValue(tab == Tab.PACKS ? packSearch : modSearch);
        inventorySearch.setResponder(value -> {
            if (tab == Tab.MODS) modSearch = value;
            else if (tab == Tab.PACKS) packSearch = value;
            rebuild();
        });
        int footerWidth = (paneWidth - 2 * gap) / 3;
        button("Назад", left, height - 30, footerWidth, this::onClose);
        copyButton = button("Копировать вкладку", left + footerWidth + gap, height - 30, footerWidth, () ->
                minecraft.keyboardHandler.setClipboard(lines.stream().map(Component::getString).collect(Collectors.joining("\n"))));
        exportButton = button("Сохранить JSON", left + 2 * (footerWidth + gap), height - 30,
                paneWidth - 2 * (footerWidth + gap), this::exportReport);
        exportButton.setTooltip(Tooltip.create(Component.literal("Сохранить весь отчёт в avilixlogger-reports внутри папки игры")));
        rebuild();
    }

    private Button button(String label, int x, int y, int w, Runnable action) {
        return addRenderableWidget(new LoggerGuiWidgets.ScaledTextButton(x, y, w, 20, Component.literal(label),
                b -> action.run(), this::scale));
    }

    private double scale() { return LogViewerScreen.sharedControlScale(width, height); }

    private void changeName(String value) {
        if (nickname.equals(value)) return;
        nickname = value;
        reportRequest = previewRequest = commandsRequest = 0;
        snapshot = null;
        modSearch = packSearch = "";
        inventorySearch.setValue("");
        exportPending = false;
        exportStatus = "";
        commands = List.of();
        commandsLoaded = false;
        historyRequest = 0;
        historyPage = historyPages = 1;
        historyLoaded = false;
        historyStatus = "";
        historyRows = List.of();
        status = "Откройте сохранённый отчёт или обновите его, если игрок онлайн.";
        commandStatus = "Нажмите «Команды», чтобы загрузить записи для этого ника.";
        rebuild();
    }

    private void openTab(Tab value) {
        tab = value;
        if (showsInventorySearch()) inventorySearch.setValue(tab == Tab.PACKS ? packSearch : modSearch);
        if (tab == Tab.COMMANDS && !commandsLoaded && commandsRequest == 0 && ClientReportViewPayloads.validName(nickname)) {
            send(Action.COMMANDS);
        } else if (tab == Tab.HISTORY && !historyLoaded && historyRequest == 0) {
            sendHistory(1);
        }
        rebuild();
    }

    private static boolean historyAvailable() {
        var connection = Minecraft.getInstance().getConnection();
        return connection != null && connection.hasChannel(ClientReportViewPayloads.HistoryQuery.TYPE)
                && connection.hasChannel(ClientReportViewPayloads.HistoryView.TYPE);
    }

    private void sendHistory(int page) {
        if (!available() || !historyAvailable() || !ClientReportViewPayloads.validName(nickname)
                || page < 1 || page > historyPages || historyRequest != 0) return;
        historyRequest = ++sequence;
        historyStatus = "Загружаю историю…";
        PacketDistributor.sendToServer(new ClientReportViewPayloads.HistoryQuery(historyRequest, nickname, page));
        rebuild();
    }

    void acceptHistory(ClientReportViewPayloads.HistoryView view) {
        if (historyRequest == 0 || historyRequest != view.id()) return;
        historyRequest = 0;
        historyLoaded = !view.rows().isEmpty();
        historyPage = view.page();
        historyPages = view.pages();
        historyStatus = view.status();
        historyRows = view.rows();
        rebuild();
    }

    private void send(Action action) {
        if (!available() || !ClientReportViewPayloads.validName(nickname)) return;
        long id = ++sequence;
        if (action == Action.COMMANDS) {
            commandsRequest = id;
            commandStatus = "Загружаю серверный журнал…";
        } else {
            reportRequest = id;
            if (action == Action.CACHED) snapshot = null;
            exportPending = false;
            exportStatus = "";
            status = action == Action.REQUEST
                    ? "Обновление запрошено. Показываю прежний отчёт, пока клиент отвечает…"
                    : action == Action.ACQUIRE ? "Запрашиваю отчёт…" : "Загружаю сохранённый отчёт…";
            tab = Tab.OVERVIEW;
            // A manual refresh must not blank the report or leave an empty screen for
            // minutes. Read the cached snapshot in parallel; ignore late stale results.
            if (action == Action.REQUEST && snapshot == null) {
                previewRequest = ++sequence;
                PacketDistributor.sendToServer(new ClientReportViewPayloads.Query(previewRequest, nickname, Action.CACHED));
            } else previewRequest = 0;
        }
        rebuild();
        // Old servers do not know the appended ACQUIRE enum value.
        Action wireAction = action == Action.ACQUIRE && !Minecraft.getInstance().getConnection().hasChannel(ClientReportViewPayloads.FullView.TYPE)
                ? Action.REQUEST : action;
        PacketDistributor.sendToServer(new ClientReportViewPayloads.Query(id, nickname, wireAction));
    }

    void accept(View view) {
        if (view.id() != 0 && view.id() == reportRequest) {
            if (view.report() != null) {
                snapshot = view;
                historyLoaded = false;
                status = view.message();
            } else status = view.message();
        } else if (view.id() != 0 && view.id() == previewRequest) {
            previewRequest = 0;
            if (snapshot == null && view.report() != null) snapshot = view;
        } else if (view.id() != 0 && view.id() == commandsRequest) {
            commandsRequest = 0;
            commandsLoaded = !view.commands().isEmpty();
            commands = view.commands();
            commandStatus = view.message();
            if (exportPending && snapshot != null) saveReport();
        } else return;
        rebuild();
    }

    private void exportReport() {
        if (snapshot == null || exportPending) return;
        exportPending = true;
        if (!commandsLoaded && (commandsRequest != 0 || available())) {
            exportStatus = "Загружаю команды для файла…";
            if (commandsRequest == 0) send(Action.COMMANDS);
            else rebuild();
        } else saveReport();
    }

    private void saveReport() {
        View current = snapshot;
        if (current == null || !ClientReportViewPayloads.validName(current.player())) {
            exportPending = false;
            exportStatus = "Ник в отчёте не подходит для имени файла.";
            rebuild();
            return;
        }
        List<String> currentCommands = commands;
        String currentCommandStatus = commandStatus;
        Path directory = minecraft.gameDirectory.toPath().resolve("avilixlogger-reports");
        Minecraft client = minecraft;
        exportStatus = "Сохраняю отчёт…";
        rebuild();
        Util.ioPool().execute(() -> {
            String result;
            try {
                var gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
                var json = new JsonObject();
                json.addProperty("player", current.player());
                json.addProperty("receivedAt", Instant.ofEpochMilli(current.receivedAt()).toString());
                json.addProperty("truncated", current.report().truncated());
                if (current.report().launcher() != null) json.add("launcher", current.report().launcher().toJson());
                json.add("mods", gson.toJsonTree(current.report().mods().stream().map(mod ->
                        java.util.Map.of("id", mod.id(), "version", mod.version(), "displayName", mod.displayName(), "sha256", mod.sha256())).toList()));
                json.add("resourcePacks", gson.toJsonTree(current.report().packs()));
                json.add("resourcePackHashes", gson.toJsonTree(current.report().packHashes()));
                json.add("matchedResourcePacks", gson.toJsonTree(current.matches()));
                json.add("matchedModIds", gson.toJsonTree(current.matchedModIds()));
                json.add("serverCommands", gson.toJsonTree(currentCommands));
                json.addProperty("serverCommandsStatus", currentCommandStatus);
                Files.createDirectories(directory);
                Path file = Files.createTempFile(directory, current.player() + "-", ".json");
                try {
                    Files.writeString(file, gson.toJson(json));
                } catch (IOException failure) {
                    Files.deleteIfExists(file);
                    throw failure;
                }
                result = "Сохранено · avilixlogger-reports/" + file.getFileName();
            } catch (IOException | SecurityException failure) {
                result = "Не удалось сохранить файл: " + failure.getClass().getSimpleName();
            }
            String message = result;
            client.execute(() -> {
                if (snapshot != current) return;
                exportPending = false;
                exportStatus = message;
                rebuild();
            });
        });
    }

    private void rebuild() {
        var content = new ArrayList<Component>();
        if (tab == Tab.HISTORY) {
            if (historyStatus.isEmpty()) content.add(Component.literal("Введите ник игрока для просмотра истории."));
            else content.add(heading(historyStatus));
            for (String row : historyRows) content.add(Component.literal(row));
        } else if (tab == Tab.COMMANDS) {
            content.add(heading("Серверные команды · последние 24 часа"));
            if (!commandStatus.isEmpty()) content.add(Component.literal(commandStatus));
            commands.forEach(line -> content.add(Component.literal(line)));
        } else if (snapshot == null) {
            content.add(Component.literal(status));
        } else {
            var report = snapshot.report();
            switch (tab) {
                case OVERVIEW -> {
                    content.add(heading(snapshot.player()));
                    if (!status.isEmpty()) content.add(Component.literal(status).withStyle(ChatFormatting.AQUA));
                    content.add(Component.literal("Получен · " + TIME.format(
                            Instant.ofEpochMilli(snapshot.receivedAt()).atZone(ZoneId.systemDefault()))));
                    content.add(Component.literal("Моды · " + report.mods().size() + "    Ресурс-паки · " + report.packs().size()));
                    content.add(Component.literal(ClientLauncherInfo.describe(report.launcher())));
                    if (report.truncated()) content.add(Component.literal("Список сокращён по лимиту отчёта.").withStyle(ChatFormatting.YELLOW));
                    if (!snapshot.matchedModIds().isEmpty()) {
                        content.add(heading("Совпадения по модам · " + snapshot.matchedModIds().size()));
                        snapshot.matchedModIds().forEach(id -> content.add(match(id)));
                    }
                    if (!snapshot.matches().isEmpty()) {
                        content.add(heading("Совпадения по ресурс-пакам · " + snapshot.matches().size()));
                        snapshot.matches().forEach(pack -> content.add(match(pack)));
                    }
                    content.add(Component.literal("Данные прислал клиент. Совпадение по имени требует проверки.").withStyle(ChatFormatting.GRAY));
                }
                case MODS -> {
                    String query = normalizeQuery(modSearch);
                    var visible = report.mods().stream()
                            .filter(mod -> matchesQuery(query, mod.displayName(), mod.id(), mod.sha256())).toList();
                    content.add(heading("Загруженные моды · " + inventoryCount(visible.size(), report.mods().size(), query)));
                    if (visible.isEmpty() && !query.isEmpty()) content.add(Component.literal("Ничего не найдено."));
                    var matchedMods = new HashSet<>(snapshot.matchedModIds());
                    for (var mod : visible) {
                        content.add((matchedMods.contains(mod.id()) ? match(mod.label()) : Component.literal(mod.label()))
                                .append(Component.literal("  ·  " + mod.version()).withStyle(ChatFormatting.GRAY)));
                        if (!mod.sha256().isEmpty()) content.add(Component.literal("SHA-256  " + mod.sha256()).withStyle(ChatFormatting.GRAY));
                    }
                }
                case PACKS -> {
                    String query = normalizeQuery(packSearch);
                    var visible = report.packs().stream()
                            .filter(pack -> matchesQuery(query, pack, report.packHashes().getOrDefault(pack, ""))).toList();
                    content.add(heading("Выбранные ресурс-паки · " + inventoryCount(visible.size(), report.packs().size(), query)));
                    if (visible.isEmpty() && !query.isEmpty()) content.add(Component.literal("Ничего не найдено."));
                    var matches = new HashSet<>(snapshot.matches());
                    for (String pack : visible) {
                        content.add(matches.contains(pack) ? match(pack) : Component.literal(pack));
                        String hash = report.packHashes().get(pack);
                        if (hash != null) content.add(Component.literal("SHA-256  " + hash).withStyle(ChatFormatting.GRAY));
                    }
                }
                case COMMANDS, HISTORY -> throw new IllegalStateException("Separate report view");
            }
        }
        lines = List.copyOf(content);
        scroll = 0;
        inventorySearch.visible = showsInventorySearch();
        inventorySearch.active = inventorySearch.visible;
        if (!inventorySearch.visible && getFocused() == inventorySearch) setFocused(null);
        previousHistory.visible = nextHistory.visible = tab == Tab.HISTORY;
        previousHistory.active = tab == Tab.HISTORY && historyRequest == 0 && historyPage > 1;
        nextHistory.active = tab == Tab.HISTORY && historyRequest == 0 && historyPage < historyPages;
        for (int i = 0; i < tabs.size(); i++) {
            tabs.get(i).active = i != tab.ordinal()
                    || tab == Tab.COMMANDS && !commandsLoaded && commandsRequest == 0
                    || tab == Tab.HISTORY && !historyLoaded && historyRequest == 0;
        }
        if (freshButton != null) {
            boolean valid = ClientReportViewPayloads.validName(nickname);
            acquireButton.active = valid;
            freshButton.active = valid;
            cachedButton.active = valid;
            exportButton.active = snapshot != null && !exportPending;
            copyButton.active = switch (tab) {
                case HISTORY -> !historyRows.isEmpty();
                case COMMANDS -> !commands.isEmpty();
                default -> snapshot != null;
            };
        }
    }

    private boolean showsInventorySearch() { return tab == Tab.MODS || tab == Tab.PACKS; }

    private int contentTop() { return showsInventorySearch() || tab == Tab.HISTORY ? 136 : 112; }

    private static String normalizeQuery(String query) { return query.strip().toLowerCase(java.util.Locale.ROOT); }

    private static boolean matchesQuery(String query, String... fields) {
        if (query.isEmpty()) return true;
        for (String field : fields) if (field.toLowerCase(java.util.Locale.ROOT).contains(query)) return true;
        return false;
    }

    private static String inventoryCount(int visible, int total, String query) {
        return query.isEmpty() ? Integer.toString(total) : visible + " / " + total;
    }

    private static Component heading(String text) { return Component.literal(text).withStyle(ChatFormatting.GOLD); }
    private static net.minecraft.network.chat.MutableComponent match(String pack) { return Component.literal("⚠ " + pack).withStyle(ChatFormatting.YELLOW); }

    @Override public void render(GuiGraphics g, int x, int y, float dt) {
        LoggerGuiWidgets.beginFrame(g, width, height, false);
        g.drawCenteredString(font, title, width / 2, 13, 0xFFD700);
        int top = contentTop();
        int bottom = height - 45;
        if (bottom > top) {
            LoggerGuiWidgets.journalBackground(g, left, top, left + paneWidth, bottom);
            var wrapped = layout.get(font, lines, paneWidth - 20);
            int visible = Math.max(1, (bottom - top - 12) / LINE_HEIGHT);
            scroll = Math.min(scroll, Math.max(0, wrapped.size() - visible));
            g.enableScissor(left + 8, top + 5, left + paneWidth - 7, bottom - 4);
            for (int i = scroll; i < Math.min(scroll + visible, wrapped.size()); i++) {
                g.drawString(font, wrapped.get(i), left + 9, top + 7 + (i - scroll) * LINE_HEIGHT, 0xFFE7EDF5);
            }
            g.disableScissor();
            if (wrapped.size() > visible) {
                int track = bottom - top - 12;
                int thumb = Math.max(10, track * visible / wrapped.size());
                int start = top + 6 + (track - thumb) * scroll / (wrapped.size() - visible);
                g.fill(left + paneWidth - 5, start, left + paneWidth - 2, start + thumb, 0xFF8295AE);
            }
        }
        if (!exportStatus.isEmpty()) {
            g.drawString(font, font.plainSubstrByWidth(exportStatus, paneWidth), left, height - 42, 0xD9E0EA);
        }
        for (var widget : renderables) widget.render(g, x, y, dt);
    }

    @Override public boolean mouseScrolled(double x, double y, double dx, double dy) {
        if (x < left || x >= left + paneWidth || y < contentTop() || y >= height - 45) return super.mouseScrolled(x, y, dx, dy);
        scroll = Math.max(0, scroll - 3 * (int) Math.signum(dy));
        return true;
    }

    @Override public void renderBackground(GuiGraphics g, int x, int y, float dt) {}
    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { minecraft.setScreen(parent); }
}
