package dev.viniciusith.syncer.client;

import com.mojang.logging.LogUtils;
import dev.viniciusith.syncer.network.AdminModeResultPayload;
import dev.viniciusith.syncer.network.AdminSetModModePayload;
import dev.viniciusith.syncer.network.AdminSnapshotRequestPayload;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ContainerObjectSelectionList;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.util.FormattedCharSequence;
import net.neoforged.neoforge.network.PacketDistributor;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Operator administration screen opened from the NeoForge mod list
 * (Mods -> Server Sync -> Config). Loads the server admin snapshot over
 * optional play payloads and allows toggling each server mod between
 * "Synced to both" and "Server only". State survives screen re-initialization
 * (window resizes), and requests are only sent on first open or Refresh.
 */
public final class SyncerAdminScreen extends Screen {
    private static final Logger LOGGER = LogUtils.getLogger();

    private static final int COLOR_TITLE = 0xFFFFFF;
    private static final int COLOR_TEXT = 0xFFFFFF;
    private static final int COLOR_MUTED = 0xA0A0A0;
    private static final int COLOR_WARNING = 0xFFFF55;
    private static final int COLOR_ERROR = 0xFF5555;
    private static final int COLOR_SUCCESS = 0x55FF55;

    private static final int ROW_HEIGHT = 28;
    private static final int TOGGLE_WIDTH = 116;
    private static final int TOGGLE_HEIGHT = 18;
    private static final int MAX_SHOWN_WARNINGS = 3;
    private static final int MAX_SHOWN_CONFIG_FILES = 8;
    private static final int BOTTOM_BUTTON_HEIGHT = 20;
    private static final long PENDING_TOGGLE_TIMEOUT_MS = 10_000L;
    private static final long REQUEST_TIMEOUT_MS = 10_000L;

    private enum View {
        OFFLINE,
        LOADING,
        READY,
        UNAUTHORIZED,
        ERROR
    }

    private final Screen parent;

    private View view = View.LOADING;
    private boolean screenInitialized;
    private boolean pendingInitialSend;
    private boolean requestPending;
    private long requestPendingSinceMillis;

    private SyncerAdminSnapshot snapshot;
    private final Map<String, ModRow> rows = new LinkedHashMap<>();
    private @Nullable Component errorMessage;
    private @Nullable Component unauthorizedMessage;
    private @Nullable Component statusMessage;
    private int statusColor = COLOR_TEXT;

    private @Nullable AdminList list;

    public SyncerAdminScreen(@Nullable Screen parent) {
        super(Component.translatable("syncer.admin.screen.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        if (!this.screenInitialized) {
            this.screenInitialized = true;
            if (!this.isConnected()) {
                this.view = View.OFFLINE;
            } else {
                this.view = View.LOADING;
                this.pendingInitialSend = true;
            }
        }

        this.buildWidgets();

        if (this.pendingInitialSend) {
            this.pendingInitialSend = false;
            this.requestPending = true;
            this.requestPendingSinceMillis = System.currentTimeMillis();
            if (!this.sendPayload(new AdminSnapshotRequestPayload(), AdminSnapshotRequestPayload.TYPE)) {
                this.requestPending = false;
                this.requestPendingSinceMillis = 0L;
                this.view = View.ERROR;
                this.errorMessage = Component.translatable("syncer.admin.screen.unsupported");
                this.rebuildWidgets();
            }
        }
    }

    private void buildWidgets() {
        int footerY = this.height - 32;

        if (this.view == View.READY && this.snapshot != null) {
            int listTop = this.headerBottom() + 4;
            int listBottom = Math.max(listTop + 30, this.height - 48);
            double preservedScroll = this.list != null ? this.list.getScrollAmount() : 0.0;
            AdminList newList = new AdminList(this.minecraft, this.width, listBottom - listTop, listTop);
            this.populateList(newList);
            newList.setScrollAmount(preservedScroll);
            this.list = newList;
            this.addRenderableWidget(newList);
        } else {
            this.list = null;
        }

        if (this.view == View.OFFLINE) {
            Button done = Button.builder(
                            Component.translatable("syncer.admin.screen.button.done"),
                            button -> this.leaveToParent())
                    .bounds(this.width / 2 - 60, footerY, 120, BOTTOM_BUTTON_HEIGHT)
                    .build();
            this.addRenderableWidget(done);
            return;
        }

        int buttonWidth = 120;
        int gap = 8;
        int total = buttonWidth * 2 + gap;
        int left = this.width / 2 - total / 2;

        Button refresh = Button.builder(
                        Component.translatable("syncer.admin.screen.button.refresh"),
                        button -> this.requestSnapshot())
                .bounds(left, footerY, buttonWidth, BOTTOM_BUTTON_HEIGHT)
                .build();
        refresh.active = this.view != View.LOADING;
        this.addRenderableWidget(refresh);

        Button done = Button.builder(
                        Component.translatable("syncer.admin.screen.button.done"),
                        button -> this.leaveToParent())
                .bounds(left + buttonWidth + gap, footerY, buttonWidth, BOTTOM_BUTTON_HEIGHT)
                .build();
        this.addRenderableWidget(done);
    }

    private void populateList(AdminList target) {
        Font font = this.font;

        target.add(new SectionEntry(font, Component.translatable("syncer.admin.screen.section.server_mods"), COLOR_TITLE));
        if (this.rows.isEmpty()) {
            target.add(new TextEntry(font, Component.translatable("syncer.admin.screen.empty.server_mods"), null, COLOR_MUTED));
        } else {
            for (ModRow row : this.rows.values()) {
                target.add(new ModEntry(row, font, this::toggle));
            }
        }

        target.add(new SectionEntry(font, Component.translatable("syncer.admin.screen.section.client_mods"), COLOR_TITLE));
        target.add(new TextEntry(font, Component.translatable("syncer.admin.screen.client_only.hint"), null, COLOR_MUTED));
        if (this.snapshot.clientMods().isEmpty()) {
            target.add(new TextEntry(font, Component.translatable("syncer.admin.screen.empty.client_mods"), null, COLOR_MUTED));
        } else {
            for (SyncerAdminSnapshot.ClientMod mod : this.snapshot.clientMods()) {
                target.add(new TextEntry(
                        font,
                        modTitle(mod.displayName(), mod.fileName(), mod.version()),
                        Component.literal(mod.fileName()),
                        COLOR_TEXT));
            }
        }

        target.add(new SectionEntry(font, Component.translatable("syncer.admin.screen.section.configs"), COLOR_TITLE));
        target.add(new TextEntry(
                font,
                Component.translatable("syncer.admin.screen.config.convention"),
                Component.translatable("syncer.admin.screen.config.count", this.snapshot.configCount()),
                COLOR_TEXT));

        List<String> configFiles = this.snapshot.configFiles();
        int shown = 0;
        for (String path : configFiles) {
            if (shown >= MAX_SHOWN_CONFIG_FILES) {
                break;
            }
            target.add(new TextEntry(font, Component.literal(path == null ? "" : path), null, COLOR_TEXT));
            shown++;
        }
        int totalConfigs = Math.max(this.snapshot.configCount(), configFiles.size());
        if (totalConfigs > shown) {
            target.add(new TextEntry(
                    font,
                    Component.translatable("syncer.admin.screen.config.more", totalConfigs - shown),
                    null,
                    COLOR_MUTED));
        } else if (configFiles.isEmpty()) {
            target.add(new TextEntry(font, Component.translatable("syncer.admin.screen.empty.configs"), null, COLOR_MUTED));
        }
    }

    @Override
    public void tick() {
        super.tick();
        long now = System.currentTimeMillis();
        if (this.requestPending) {
            if (!this.isConnected()) {
                this.failSnapshotRequest(Component.translatable("syncer.admin.screen.load_disconnected"));
                return;
            }
            if (now - this.requestPendingSinceMillis >= REQUEST_TIMEOUT_MS) {
                this.failSnapshotRequest(Component.translatable("syncer.admin.screen.load_timeout"));
                return;
            }
        }
        if (this.rows.isEmpty()) {
            return;
        }
        boolean connected = this.isConnected();
        Component lastStatus = null;
        for (ModRow row : this.rows.values()) {
            if (!row.pending) {
                continue;
            }
            if (!connected) {
                row.pending = false;
                row.pendingSinceMillis = 0L;
                if (row.entry != null) {
                    row.entry.updateToggle();
                }
                lastStatus = Component.translatable(
                        "syncer.admin.screen.save_disconnected", row.mod.fileName());
            } else if (now - row.pendingSinceMillis >= PENDING_TOGGLE_TIMEOUT_MS) {
                row.pending = false;
                row.pendingSinceMillis = 0L;
                if (row.entry != null) {
                    row.entry.updateToggle();
                }
                lastStatus = Component.translatable(
                        "syncer.admin.screen.save_timeout", row.mod.fileName());
            }
        }
        if (lastStatus != null) {
            this.setStatus(lastStatus, COLOR_ERROR);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        graphics.drawCenteredString(this.font, this.title, this.width / 2, 12, COLOR_TITLE);

        switch (this.view) {
            case OFFLINE -> this.renderOffline(graphics);
            case LOADING -> this.renderLoading(graphics);
            case READY -> this.renderReady(graphics);
            case UNAUTHORIZED -> this.renderUnauthorized(graphics);
            case ERROR -> this.renderError(graphics);
        }

        if (this.statusMessage != null) {
            int maxWidth = Math.max(40, this.width - 30);
            String text = this.font.plainSubstrByWidth(this.statusMessage.getString(), maxWidth);
            graphics.drawCenteredString(this.font, text, this.width / 2, this.height - 44, this.statusColor);
        }
    }

    private void renderOffline(GuiGraphics graphics) {
        int maxWidth = this.contentWidth();
        int y = Math.max(44, this.height / 2 - 40);
        y = this.drawCenteredLines(graphics, Component.translatable("syncer.admin.screen.offline"), y, COLOR_TEXT, maxWidth);
        y += 8;
        this.drawCenteredLines(graphics, Component.translatable("syncer.admin.screen.offline.hint"), y, COLOR_MUTED, maxWidth);
    }

    private void renderLoading(GuiGraphics graphics) {
        int y = Math.max(44, this.height / 2 - 10);
        this.drawCenteredLines(graphics, Component.translatable("syncer.admin.screen.loading"), y, COLOR_TEXT, this.contentWidth());
    }

    private void renderReady(GuiGraphics graphics) {
        int y = 26;
        int maxWidth = this.contentWidth();
        for (HeaderLine line : this.headerLines()) {
            y = this.drawCenteredLines(graphics, line.text(), y, line.color(), maxWidth);
        }
    }

    private void renderUnauthorized(GuiGraphics graphics) {
        int maxWidth = this.contentWidth();
        int y = 48;
        Component message = this.unauthorizedMessage != null
                ? this.unauthorizedMessage
                : Component.translatable("syncer.admin.unauthorized");
        y = this.drawCenteredLines(graphics, message, y, COLOR_WARNING, maxWidth);
        y += 8;
        this.drawCenteredLines(
                graphics,
                Component.translatable("syncer.admin.screen.unauthorized.hint"),
                y,
                COLOR_MUTED,
                maxWidth);
    }

    private void renderError(GuiGraphics graphics) {
        int maxWidth = this.contentWidth();
        int y = 40;
        y = this.drawCenteredLines(
                graphics,
                Component.translatable("syncer.admin.screen.error.title"),
                y,
                COLOR_ERROR,
                maxWidth);
        y += 8;
        Component message = this.errorMessage != null
                ? this.errorMessage
                : Component.translatable("syncer.admin.screen.error.generic");
        this.drawCenteredLines(graphics, message, y, COLOR_TEXT, maxWidth);
    }

    private List<HeaderLine> headerLines() {
        List<HeaderLine> lines = new ArrayList<>();
        if (this.snapshot == null) {
            return lines;
        }
        Component revision = this.snapshot.revision() == null || this.snapshot.revision().isBlank()
                ? Component.translatable("syncer.admin.screen.revision_unknown")
                : Component.literal(shortenRevision(this.snapshot.revision()));
        lines.add(new HeaderLine(
                Component.translatable("syncer.admin.screen.summary.revision", revision),
                COLOR_TEXT));

        boolean running = this.snapshot.httpRunning();
        lines.add(new HeaderLine(
                running
                        ? Component.translatable("syncer.admin.screen.summary.http_running", this.snapshot.syncPort())
                        : Component.translatable("syncer.admin.screen.summary.http_stopped", this.snapshot.syncPort()),
                running ? COLOR_TEXT : COLOR_WARNING));

        int synced = 0;
        for (ModRow row : this.rows.values()) {
            if (row.synced) {
                synced++;
            }
        }
        int serverOnly = this.rows.size() - synced;
        lines.add(new HeaderLine(
                Component.translatable(
                        "syncer.admin.screen.summary.counts",
                        synced,
                        serverOnly,
                        this.snapshot.clientMods().size(),
                        this.snapshot.configCount()),
                COLOR_TEXT));

        List<String> warnings = this.snapshot.warnings();
        lines.add(new HeaderLine(
                Component.translatable("syncer.admin.screen.summary.warnings", warnings.size()),
                warnings.isEmpty() ? COLOR_TEXT : COLOR_WARNING));
        int shown = 0;
        for (String warning : warnings) {
            if (shown >= MAX_SHOWN_WARNINGS) {
                lines.add(new HeaderLine(
                        Component.translatable("syncer.admin.screen.warning.more", warnings.size() - shown),
                        COLOR_WARNING));
                break;
            }
            lines.add(new HeaderLine(
                    Component.translatable("syncer.admin.screen.warning.entry", warning == null ? "" : warning),
                    COLOR_WARNING));
            shown++;
        }
        return lines;
    }

    private int headerBottom() {
        int maxWidth = this.contentWidth();
        int y = 26;
        for (HeaderLine line : this.headerLines()) {
            y += this.wrappedLineCount(line.text(), maxWidth) * this.lineStep();
        }
        return y;
    }

    private int contentWidth() {
        return Math.max(160, Math.min(520, this.width - 30));
    }

    private int lineStep() {
        return this.font.lineHeight + 1;
    }

    private int wrappedLineCount(Component component, int maxWidth) {
        return Math.max(1, this.font.split(component, maxWidth).size());
    }

    private int drawCenteredLines(GuiGraphics graphics, Component text, int y, int color, int maxWidth) {
        List<FormattedCharSequence> lines = this.font.split(text, maxWidth);
        for (FormattedCharSequence line : lines) {
            graphics.drawCenteredString(this.font, line, this.width / 2, y, color);
            y += this.lineStep();
        }
        return y;
    }

    /** Handles a parsed snapshot routed from the network bridge on the main thread. */
    public void onSnapshot(SyncerAdminSnapshot snapshot) {
        if (!this.isStillOpen()) {
            return;
        }
        this.requestPending = false;
        this.requestPendingSinceMillis = 0L;
        this.snapshot = snapshot;
        this.rows.clear();
        this.errorMessage = null;
        this.unauthorizedMessage = null;
        this.statusMessage = null;
        this.list = null;

        if (snapshot.error() != null && !snapshot.error().isBlank()) {
            this.view = View.ERROR;
            this.errorMessage = snapshot.message().isBlank()
                    ? Component.translatable("syncer.admin.screen.error.generic")
                    : Component.literal(snapshot.message());
        } else if (!snapshot.authorized()) {
            this.view = View.UNAUTHORIZED;
            this.unauthorizedMessage = snapshot.message().isBlank()
                    ? Component.translatable("syncer.admin.unauthorized")
                    : Component.literal(snapshot.message());
        } else {
            this.view = View.READY;
            for (SyncerAdminSnapshot.ServerMod mod : snapshot.serverMods()) {
                this.rows.put(mod.fileName(), new ModRow(mod));
            }
        }
        this.rebuildWidgets();
    }

    /** Handles malformed snapshot JSON without crashing. */
    public void onSnapshotParseError(String detail) {
        if (!this.isStillOpen()) {
            return;
        }
        this.requestPending = false;
        this.requestPendingSinceMillis = 0L;
        this.view = View.ERROR;
        this.snapshot = null;
        this.rows.clear();
        this.list = null;
        this.statusMessage = null;
        this.unauthorizedMessage = null;
        this.errorMessage = Component.translatable(
                "syncer.admin.screen.malformed",
                detail == null || detail.isBlank()
                        ? Component.translatable("syncer.admin.screen.malformed.detail_unknown").getString()
                        : detail);
        this.rebuildWidgets();
    }

    /** Handles a server mode-toggle acknowledgement on the main thread. */
    public void onModeResult(AdminModeResultPayload payload) {
        if (!this.isStillOpen() || payload == null) {
            return;
        }
        String fileName = payload.fileName() == null ? "" : payload.fileName();
        ModRow row = this.rows.get(fileName);
        if (row == null) {
            LOGGER.debug("Ignoring Syncer admin mode result for unknown mod '{}'", fileName);
            if (!payload.success()) {
                this.setStatus(
                        Component.translatable("syncer.admin.screen.save_failed", messageOrFallback(payload.message())),
                        COLOR_ERROR);
            }
            return;
        }
        row.pending = false;
        row.pendingSinceMillis = 0L;
        if (payload.success()) {
            row.synced = payload.sync();
            this.setStatus(Component.translatable("syncer.admin.screen.saved"), COLOR_SUCCESS);
        } else {
            // Keep the previously confirmed mode.
            this.setStatus(
                    Component.translatable("syncer.admin.screen.save_failed", messageOrFallback(payload.message())),
                    COLOR_ERROR);
        }
        if (row.entry != null) {
            row.entry.updateToggle();
        }
    }

    private void toggle(ModRow row) {
        if (row == null || row.pending) {
            return;
        }
        if (!this.isConnected()) {
            this.view = View.OFFLINE;
            this.snapshot = null;
            this.rows.clear();
            this.list = null;
            this.statusMessage = null;
            this.rebuildWidgets();
            return;
        }
        boolean newSync = !row.synced;
        row.pending = true;
        row.pendingSinceMillis = System.currentTimeMillis();
        this.statusMessage = null;
        if (row.entry != null) {
            row.entry.updateToggle();
        }
        if (!this.sendPayload(
                new AdminSetModModePayload(row.mod.fileName(), newSync),
                AdminSetModModePayload.TYPE)) {
            row.pending = false;
            row.pendingSinceMillis = 0L;
            if (row.entry != null) {
                row.entry.updateToggle();
            }
            this.setStatus(
                    Component.translatable(
                            "syncer.admin.screen.save_failed",
                            Component.translatable("syncer.admin.screen.unsupported").getString()),
                    COLOR_ERROR);
        }
    }

    private void requestSnapshot() {
        if (this.view == View.LOADING) {
            return;
        }
        if (!this.isConnected()) {
            this.view = View.OFFLINE;
            this.snapshot = null;
            this.rows.clear();
            this.errorMessage = null;
            this.unauthorizedMessage = null;
            this.statusMessage = null;
            this.list = null;
            this.rebuildWidgets();
            return;
        }
        this.view = View.LOADING;
        this.snapshot = null;
        this.rows.clear();
        this.errorMessage = null;
        this.unauthorizedMessage = null;
        this.statusMessage = null;
        this.list = null;
        this.requestPending = true;
        this.requestPendingSinceMillis = System.currentTimeMillis();
        if (!this.sendPayload(new AdminSnapshotRequestPayload(), AdminSnapshotRequestPayload.TYPE)) {
            this.requestPending = false;
            this.requestPendingSinceMillis = 0L;
            this.view = View.ERROR;
            this.errorMessage = Component.translatable("syncer.admin.screen.unsupported");
        }
        this.rebuildWidgets();
    }

    private void failSnapshotRequest(Component message) {
        this.requestPending = false;
        this.requestPendingSinceMillis = 0L;
        this.view = View.ERROR;
        this.snapshot = null;
        this.rows.clear();
        this.list = null;
        this.statusMessage = null;
        this.unauthorizedMessage = null;
        this.errorMessage = message;
        this.rebuildWidgets();
    }

    private boolean sendPayload(CustomPacketPayload payload, CustomPacketPayload.Type<?> type) {
        try {
            Minecraft minecraft = this.minecraft != null ? this.minecraft : Minecraft.getInstance();
            if (minecraft == null || minecraft.player == null || minecraft.getConnection() == null) {
                return false;
            }
            ClientPacketListener listener = minecraft.getConnection();
            if (!listener.hasChannel(type)) {
                LOGGER.info("Syncer admin channel {} is not available on this connection", type.id());
                return false;
            }
            PacketDistributor.sendToServer(payload);
            return true;
        } catch (Throwable t) {
            LOGGER.warn("Failed to send Syncer admin payload {}: {}", type.id(), t.toString());
            return false;
        }
    }

    private boolean isConnected() {
        Minecraft minecraft = this.minecraft != null ? this.minecraft : Minecraft.getInstance();
        return minecraft != null && minecraft.player != null && minecraft.getConnection() != null;
    }

    private boolean isStillOpen() {
        Minecraft minecraft = Minecraft.getInstance();
        return minecraft != null && minecraft.screen == this;
    }

    private void setStatus(Component message, int color) {
        this.statusMessage = message;
        this.statusColor = color;
    }

    private static Component messageOrFallback(@Nullable String message) {
        return message == null || message.isBlank()
                ? Component.translatable("syncer.admin.screen.error.generic")
                : Component.literal(message);
    }

    private static Component modTitle(String displayName, String fileName, String version) {
        String name = displayName == null || displayName.isBlank()
                ? (fileName == null ? "" : fileName)
                : displayName;
        String ver = version == null ? "" : version.trim();
        return Component.literal(ver.isEmpty() ? name : name + " " + ver);
    }

    private static String shortenRevision(String revision) {
        String trimmed = revision == null ? "" : revision.trim();
        if (trimmed.length() <= 12) {
            return trimmed;
        }
        return trimmed.substring(0, 12) + "...";
    }

    private void leaveToParent() {
        if (this.minecraft == null) {
            return;
        }
        Screen target = this.parent != null ? this.parent : new TitleScreen();
        this.minecraft.setScreen(target);
    }

    @Override
    public void onClose() {
        this.leaveToParent();
    }

    private record HeaderLine(Component text, int color) {
    }

    private static final class ModRow {
        private final SyncerAdminSnapshot.ServerMod mod;
        private boolean synced;
        private boolean pending;
        private long pendingSinceMillis;
        private @Nullable ModEntry entry;

        private ModRow(SyncerAdminSnapshot.ServerMod mod) {
            this.mod = mod;
            this.synced = mod.synced();
        }
    }

    private static abstract class AdminEntry extends ContainerObjectSelectionList.Entry<AdminEntry> {
        @Override
        public List<? extends GuiEventListener> children() {
            return List.of();
        }

        @Override
        public List<? extends NarratableEntry> narratables() {
            return List.of();
        }
    }

    private static final class SectionEntry extends AdminEntry {
        private final Font font;
        private final Component label;
        private final int color;

        private SectionEntry(Font font, Component label, int color) {
            this.font = font;
            this.label = label;
            this.color = color;
        }

        @Override
        public void render(GuiGraphics graphics, int index, int rowTop, int rowLeft, int rowWidth,
                           int rowHeight, int mouseX, int mouseY, boolean hovered, float partialTick) {
            String text = this.font.plainSubstrByWidth(this.label.getString(), Math.max(20, rowWidth - 4));
            graphics.drawString(this.font, text, rowLeft + 2, rowTop + (rowHeight - this.font.lineHeight) / 2, this.color, false);
        }
    }

    private static final class TextEntry extends AdminEntry {
        private final Font font;
        private final Component line1;
        private final @Nullable Component line2;
        private final int color;

        private TextEntry(Font font, Component line1, @Nullable Component line2, int color) {
            this.font = font;
            this.line1 = line1;
            this.line2 = line2;
            this.color = color;
        }

        @Override
        public void render(GuiGraphics graphics, int index, int rowTop, int rowLeft, int rowWidth,
                           int rowHeight, int mouseX, int mouseY, boolean hovered, float partialTick) {
            int maxWidth = Math.max(20, rowWidth - 8);
            int line1Y = this.line2 != null ? rowTop + 4 : rowTop + (rowHeight - this.font.lineHeight) / 2;
            String text1 = this.font.plainSubstrByWidth(this.line1.getString(), maxWidth);
            graphics.drawString(this.font, text1, rowLeft + 4, line1Y, this.color, false);
            if (this.line2 != null) {
                String text2 = this.font.plainSubstrByWidth(this.line2.getString(), maxWidth);
                graphics.drawString(this.font, text2, rowLeft + 4, rowTop + 15, COLOR_MUTED, false);
            }
        }
    }

    private static final class ModEntry extends AdminEntry {
        private final ModRow row;
        private final Font font;
        private final Button toggle;

        private ModEntry(ModRow row, Font font, Consumer<ModRow> onToggle) {
            this.row = row;
            this.font = font;
            this.toggle = Button.builder(Component.empty(), button -> onToggle.accept(row))
                    .bounds(0, 0, TOGGLE_WIDTH, TOGGLE_HEIGHT)
                    .build();
            row.entry = this;
            this.updateToggle();
        }

        private void updateToggle() {
            if (this.row.pending) {
                this.toggle.setMessage(Component.translatable("syncer.admin.screen.mode.saving"));
                this.toggle.active = false;
            } else {
                this.toggle.setMessage(Component.translatable(
                        this.row.synced
                                ? "syncer.admin.screen.mode.synced"
                                : "syncer.admin.screen.mode.server_only"));
                this.toggle.active = true;
            }
        }

        @Override
        public void render(GuiGraphics graphics, int index, int rowTop, int rowLeft, int rowWidth,
                           int rowHeight, int mouseX, int mouseY, boolean hovered, float partialTick) {
            if (hovered) {
                graphics.fill(rowLeft, rowTop, rowLeft + rowWidth, rowTop + rowHeight, 0x20FFFFFF);
            }
            int buttonX = rowLeft + rowWidth - TOGGLE_WIDTH - 4;
            int buttonY = rowTop + (rowHeight - TOGGLE_HEIGHT) / 2;
            this.toggle.setPosition(buttonX, buttonY);
            this.toggle.render(graphics, mouseX, mouseY, partialTick);

            int textWidth = Math.max(20, buttonX - rowLeft - 8);
            Component title = modTitle(this.row.mod.displayName(), this.row.mod.fileName(), this.row.mod.version());
            String line1 = this.font.plainSubstrByWidth(title.getString(), textWidth);
            String line2 = this.font.plainSubstrByWidth(this.row.mod.fileName(), textWidth);
            graphics.drawString(this.font, line1, rowLeft + 4, rowTop + 4, COLOR_TEXT, false);
            graphics.drawString(this.font, line2, rowLeft + 4, rowTop + 15, COLOR_MUTED, false);
        }

        @Override
        public List<? extends GuiEventListener> children() {
            return List.of(this.toggle);
        }

        @Override
        public List<? extends NarratableEntry> narratables() {
            return List.of(this.toggle);
        }
    }

    private final class AdminList extends ContainerObjectSelectionList<AdminEntry> {
        private AdminList(Minecraft minecraft, int width, int height, int y) {
            super(minecraft, width, height, y, ROW_HEIGHT);
            this.centerListVertically = false;
        }

        private void add(AdminEntry entry) {
            this.addEntry(entry);
        }

        @Override
        public int getRowWidth() {
            return Math.max(140, Math.min(500, SyncerAdminScreen.this.width - 50));
        }
    }
}
