package dev.viniciusith.syncer.client;

import com.mojang.logging.LogUtils;
import dev.viniciusith.syncer.core.ActionType;
import dev.viniciusith.syncer.core.FileKind;
import dev.viniciusith.syncer.core.InstallOutcome;
import dev.viniciusith.syncer.core.InstallState;
import dev.viniciusith.syncer.core.InstallStateStore;
import dev.viniciusith.syncer.core.PlannedAction;
import dev.viniciusith.syncer.core.ProgressListener;
import dev.viniciusith.syncer.core.ServerAdvertisement;
import dev.viniciusith.syncer.core.SyncHttpClient;
import dev.viniciusith.syncer.core.SyncInstaller;
import dev.viniciusith.syncer.core.SyncManifest;
import dev.viniciusith.syncer.core.SyncPlan;
import dev.viniciusith.syncer.core.SyncPlanner;
import dev.viniciusith.syncer.core.SyncProtocol;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.neoforged.fml.loading.FMLPaths;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * State-driven pre-join sync screen: checks the manifest, asks for
 * confirmation, downloads/applies files with progress, and reports success or
 * failure. State survives screen re-initialization (window resizes).
 */
public final class SyncerSyncScreen extends Screen {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(5);

    private static final int COLOR_TITLE = 0xFFFFFF;
    private static final int COLOR_TEXT = 0xFFFFFF;
    private static final int COLOR_MUTED = 0xA0A0A0;
    private static final int COLOR_WARNING = 0xFFFF55;
    private static final int COLOR_ERROR = 0xFF5555;
    private static final int COLOR_SUCCESS = 0x55FF55;

    private enum State {
        CHECKING,
        CONFIRM,
        SYNCING,
        SUCCESS,
        ERROR,
        UNSUPPORTED
    }

    private final Screen parent;
    private final ServerData serverData;
    private final ServerAdvertisement advertisement;

    private State state;
    private boolean checkStarted;
    private volatile boolean cancelled;
    private long jobGeneration;
    private volatile SyncHttpClient activeCheckClient;

    private Component errorHeading;
    private Component errorMessage;
    private boolean errorAllowsRetry;

    private SyncManifest manifest;
    private InstallState previousState;
    private SyncPlan plan;
    private InstallOutcome lastOutcome;

    private volatile int downloadDone;
    private volatile int downloadTotal;
    private volatile int applyDone;
    private volatile int applyTotal;
    private volatile String currentFile = "";
    private volatile boolean applyingPhase;

    public SyncerSyncScreen(Screen parent, ServerData serverData, ServerAdvertisement advertisement) {
        super(Component.translatable("syncer.sync.title"));
        this.parent = parent;
        this.serverData = serverData;
        this.advertisement = advertisement;
        if (advertisement.protocol() != SyncProtocol.PROTOCOL_VERSION) {
            this.state = State.UNSUPPORTED;
            this.errorHeading = Component.translatable("syncer.sync.error.unsupported.title");
            this.errorMessage = Component.translatable(
                    "syncer.sync.error.unsupported.message",
                    advertisement.protocol(),
                    SyncProtocol.PROTOCOL_VERSION);
            this.errorAllowsRetry = false;
        } else {
            this.state = State.CHECKING;
        }
    }

    @Override
    protected void init() {
        if (this.state == State.CHECKING && !this.checkStarted) {
            this.checkStarted = true;
            this.startCheck();
        }
        switch (this.state) {
            case CHECKING -> this.addRenderableWidget(Button.builder(
                            Component.translatable("syncer.sync.button.cancel"),
                            button -> this.leaveToParent())
                    .bounds(this.width / 2 - 75, this.height - 32, 150, 20)
                    .build());
            case CONFIRM -> this.initConfirm();
            case SYNCING -> {
                // No controls while files are being applied.
            }
            case SUCCESS -> this.initSuccess();
            case ERROR, UNSUPPORTED -> this.initError();
        }
    }

    private void initConfirm() {
        if (this.plan == null) {
            return;
        }
        int listTop = this.headerBottom() + 6;
        int listBottom = this.height - 44;
        int listHeight = Math.max(30, listBottom - listTop);
        ActionList list = new ActionList(
                this.minecraft,
                this.width,
                listHeight,
                listTop,
                18,
                this.font,
                this.plan.actions());
        this.addRenderableWidget(list);
        int y = this.height - 32;
        this.addRenderableWidget(Button.builder(
                        Component.translatable("syncer.sync.button.sync_restart"),
                        button -> this.confirmSync())
                .bounds(this.width / 2 - 155, y, 150, 20)
                .build());
        this.addRenderableWidget(Button.builder(
                        Component.translatable("syncer.sync.button.cancel"),
                        button -> this.leaveToParent())
                .bounds(this.width / 2 + 5, y, 150, 20)
                .build());
    }

    private void initSuccess() {
        int y = this.height - 32;
        this.addRenderableWidget(Button.builder(
                        Component.translatable("syncer.sync.button.quit_game"),
                        button -> {
                            if (this.minecraft != null) {
                                this.minecraft.stop();
                            }
                        })
                .bounds(this.width / 2 - 155, y, 150, 20)
                .build());
        this.addRenderableWidget(Button.builder(
                        Component.translatable("syncer.sync.button.back_to_menu"),
                        button -> this.leaveToParent())
                .bounds(this.width / 2 + 5, y, 150, 20)
                .build());
    }

    private void initError() {
        int y = this.height - 32;
        if (this.errorAllowsRetry) {
            this.addRenderableWidget(Button.builder(
                            Component.translatable("syncer.sync.button.retry"),
                            button -> this.retry())
                    .bounds(this.width / 2 - 155, y, 100, 20)
                    .build());
            this.addRenderableWidget(Button.builder(
                            Component.translatable("syncer.sync.button.cancel"),
                            button -> this.leaveToParent())
                    .bounds(this.width / 2 - 50, y, 100, 20)
                    .build());
            this.addRenderableWidget(Button.builder(
                            Component.translatable("syncer.sync.button.join_anyway"),
                            button -> this.continueJoin())
                    .bounds(this.width / 2 + 55, y, 100, 20)
                    .build());
        } else {
            this.addRenderableWidget(Button.builder(
                            Component.translatable("syncer.sync.button.cancel"),
                            button -> this.leaveToParent())
                    .bounds(this.width / 2 - 155, y, 150, 20)
                    .build());
            this.addRenderableWidget(Button.builder(
                            Component.translatable("syncer.sync.button.join_anyway"),
                            button -> this.continueJoin())
                    .bounds(this.width / 2 + 5, y, 150, 20)
                    .build());
        }
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return this.state != State.SYNCING;
    }

    @Override
    public void onClose() {
        if (this.state == State.SYNCING) {
            return;
        }
        this.leaveToParent();
    }

    @Override
    public void removed() {
        this.cancelled = true;
        this.abortActiveCheck();
        super.removed();
    }

    private void abortActiveCheck() {
        SyncHttpClient client = this.activeCheckClient;
        this.activeCheckClient = null;
        if (client != null) {
            client.abort();
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        graphics.drawCenteredString(this.font, this.title, this.width / 2, 12, COLOR_TITLE);
        switch (this.state) {
            case CHECKING -> this.renderChecking(graphics);
            case CONFIRM -> this.renderConfirm(graphics);
            case SYNCING -> this.renderSyncing(graphics);
            case SUCCESS -> this.renderSuccess(graphics);
            case ERROR, UNSUPPORTED -> this.renderError(graphics);
        }
    }

    private void renderChecking(GuiGraphics graphics) {
        int maxWidth = this.contentWidth();
        int y = Math.max(40, this.height / 2 - 40);
        y = this.drawCenteredLines(
                graphics, Component.translatable("syncer.sync.checking"), y, COLOR_TEXT, maxWidth);
        y += 6;
        this.drawCenteredLines(graphics, this.serverComponent(), y, COLOR_MUTED, maxWidth);
    }

    private void renderConfirm(GuiGraphics graphics) {
        int maxWidth = this.contentWidth();
        int y = 26;
        y = this.drawCenteredLines(graphics, this.serverComponent(), y, COLOR_MUTED, maxWidth);
        y += 2;
        y = this.drawCenteredLines(graphics, this.warningComponent(), y, COLOR_WARNING, maxWidth);
        y += 3;
        this.drawCenteredLines(graphics, this.summaryComponent(), y, COLOR_TEXT, maxWidth);
    }

    private void renderSyncing(GuiGraphics graphics) {
        int maxWidth = this.contentWidth();
        int y = Math.max(40, this.height / 2 - 40);
        Component line;
        if (this.applyingPhase) {
            line = Component.translatable(
                    "syncer.sync.progress.applying",
                    this.applyDone,
                    this.applyTotal,
                    this.currentFile.isEmpty() ? "..." : this.currentFile);
        } else if (this.downloadTotal > 0 && (this.downloadDone > 0 || !this.currentFile.isEmpty())) {
            line = Component.translatable(
                    "syncer.sync.progress.downloading",
                    this.downloadDone,
                    this.downloadTotal,
                    this.currentFile.isEmpty() ? "..." : this.currentFile);
        } else {
            line = Component.translatable("syncer.sync.progress.preparing");
        }
        y = this.drawCenteredLines(graphics, line, y, COLOR_TEXT, maxWidth);
        y += 8;
        this.drawCenteredLines(
                graphics,
                Component.translatable("syncer.sync.progress.warning"),
                y,
                COLOR_WARNING,
                maxWidth);
    }

    private void renderSuccess(GuiGraphics graphics) {
        if (this.lastOutcome == null) {
            return;
        }
        int maxWidth = this.contentWidth();
        int y = 26;
        graphics.drawCenteredString(
                this.font, Component.translatable("syncer.sync.success.title"), this.width / 2, y, COLOR_SUCCESS);
        y += 18;
        int total = this.lastOutcome.plan().actions().size();
        int downloads = this.lastOutcome.plan().downloadCount();
        int removes = this.lastOutcome.plan().removeCount();
        y = this.drawCenteredLines(
                graphics,
                Component.translatable("syncer.sync.success.message", total, downloads, removes),
                y,
                COLOR_TEXT,
                maxWidth);
        y += 8;
        Component backup = this.lastOutcome.backupDir() != null
                ? Component.translatable("syncer.sync.success.backup", this.lastOutcome.backupDir().toString())
                : Component.translatable("syncer.sync.success.backup_none");
        this.drawCenteredLines(graphics, backup, y, COLOR_MUTED, maxWidth);
    }

    private void renderError(GuiGraphics graphics) {
        int maxWidth = this.contentWidth();
        int y = 26;
        Component heading = this.errorHeading != null
                ? this.errorHeading
                : Component.translatable("syncer.sync.error.title");
        graphics.drawCenteredString(this.font, heading, this.width / 2, y, COLOR_ERROR);
        y += 18;
        if (this.errorMessage != null) {
            y = this.drawCenteredLines(graphics, this.errorMessage, y, COLOR_TEXT, maxWidth);
        }
        y += 8;
        Component hint = Component.translatable(
                this.errorAllowsRetry ? "syncer.sync.error.hint_retry" : "syncer.sync.error.hint_join");
        this.drawCenteredLines(graphics, hint, y, COLOR_MUTED, maxWidth);
    }

    private Component serverComponent() {
        String name = this.serverData.name;
        if (name == null || name.isBlank()) {
            name = this.serverData.ip;
        }
        return Component.translatable("syncer.sync.server", name == null ? "" : name);
    }

    private Component warningComponent() {
        return Component.translatable("syncer.sync.confirm.warning");
    }

    private Component summaryComponent() {
        if (this.plan == null) {
            return Component.empty();
        }
        int installs = 0;
        int replaces = 0;
        int removes = 0;
        int mods = 0;
        int configs = 0;
        for (PlannedAction action : this.plan.actions()) {
            switch (action.type()) {
                case INSTALL -> installs++;
                case REPLACE -> replaces++;
                case REMOVE -> removes++;
            }
            if (action.kind() == FileKind.MOD) {
                mods++;
            } else {
                configs++;
            }
        }
        return Component.translatable(
                "syncer.sync.confirm.summary",
                installs,
                replaces,
                removes,
                mods,
                configs,
                ByteFormat.formatBytes(this.plan.totalDownloadBytes()));
    }

    private int headerBottom() {
        int maxWidth = this.contentWidth();
        int y = 26;
        y += this.wrappedLineCount(this.serverComponent(), maxWidth) * this.lineStep();
        y += 2;
        y += this.wrappedLineCount(this.warningComponent(), maxWidth) * this.lineStep();
        y += 3;
        y += this.wrappedLineCount(this.summaryComponent(), maxWidth) * this.lineStep();
        return y;
    }

    private int contentWidth() {
        return Math.max(120, Math.min(440, this.width - 30));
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

    private void confirmSync() {
        if (this.state != State.CONFIRM) {
            return;
        }
        if (this.manifest == null || this.plan == null || this.previousState == null) {
            this.applyErrorState(
                    Component.translatable("syncer.sync.error.title"),
                    Component.translatable("syncer.sync.error.plan_unavailable"),
                    true);
            this.rebuildWidgets();
            return;
        }
        this.state = State.SYNCING;
        this.downloadDone = 0;
        this.downloadTotal = this.plan.downloadCount();
        this.applyDone = 0;
        this.applyTotal = this.plan.actions().size();
        this.currentFile = "";
        this.applyingPhase = false;
        this.rebuildWidgets();
        this.startSync();
    }

    private void retry() {
        if (this.state != State.ERROR) {
            return;
        }
        this.manifest = null;
        this.previousState = null;
        this.plan = null;
        this.lastOutcome = null;
        this.errorHeading = null;
        this.errorMessage = null;
        this.errorAllowsRetry = false;
        this.state = State.CHECKING;
        this.checkStarted = false;
        this.rebuildWidgets();
    }

    private void startCheck() {
        final long generation = ++this.jobGeneration;
        final ServerData data = this.serverData;
        final ServerAdvertisement ad = this.advertisement;
        try {
            Thread.ofVirtual().name("syncer-prejoin-check").start(() -> this.runCheck(generation, data, ad));
        } catch (Throwable t) {
            LOGGER.warn("Could not start Syncer pre-join check: {}", t.toString());
            this.state = State.ERROR;
            this.errorHeading = Component.translatable("syncer.sync.error.title");
            this.errorMessage = Component.literal(describeError(t));
            this.errorAllowsRetry = true;
        }
    }

    private void runCheck(long generation, ServerData data, ServerAdvertisement ad) {
        try {
            String host;
            try {
                host = ServerHostParser.parseHost(data.ip);
            } catch (IllegalArgumentException e) {
                this.runOnClient(() -> {
                    if (!this.isCurrent(generation)) {
                        return;
                    }
                    this.applyErrorState(
                            Component.translatable("syncer.sync.error.invalid_host.title"),
                            Component.literal(e.getMessage() == null ? "Invalid server address." : e.getMessage()),
                            true);
                    this.rebuildWidgets();
                });
                return;
            }

            Path gameDir = FMLPaths.GAMEDIR.get();
            Path modsDir = gameDir.resolve("mods");
            Path configDir = FMLPaths.CONFIGDIR.get();
            SyncManifest fetched;
            SyncHttpClient client = new SyncHttpClient(host, ad.port(), CONNECT_TIMEOUT, REQUEST_TIMEOUT);
            this.activeCheckClient = client;
            try {
                if (this.cancelled || generation != this.jobGeneration) {
                    client.abort();
                    return;
                }
                fetched = client.fetchManifest();
            } finally {
                if (this.activeCheckClient == client) {
                    this.activeCheckClient = null;
                }
                client.close();
            }
            InstallStateStore stateStore = new InstallStateStore(gameDir.resolve("syncer").resolve("state"));
            InstallState previous = stateStore.load(fetched.serverId());
            SyncPlan planned = SyncPlanner.plan(fetched, modsDir, configDir, previous);

            final SyncManifest finalManifest = fetched;
            final InstallState finalPrevious = previous;
            final SyncPlan finalPlan = planned;
            this.runOnClient(() -> {
                if (!this.isCurrent(generation)) {
                    return;
                }
                this.manifest = finalManifest;
                this.previousState = finalPrevious;
                this.plan = finalPlan;
                if (finalPlan.isEmpty()) {
                    this.continueJoin();
                } else {
                    this.state = State.CONFIRM;
                    this.rebuildWidgets();
                }
            });
        } catch (Throwable t) {
            LOGGER.warn("Syncer pre-join check failed: {}", t.toString());
            this.runOnClient(() -> {
                if (!this.isCurrent(generation)) {
                    return;
                }
                this.applyErrorState(
                        Component.translatable("syncer.sync.error.title"),
                        Component.literal(describeError(t)),
                        true);
                this.rebuildWidgets();
            });
        }
    }

    private void startSync() {
        final long generation = ++this.jobGeneration;
        final SyncManifest currentManifest = this.manifest;
        final SyncPlan currentPlan = this.plan;
        final InstallState currentPrevious = this.previousState;
        final ServerData data = this.serverData;
        final ServerAdvertisement ad = this.advertisement;
        ProgressListener listener = new ProgressListener() {
            @Override
            public void onDownload(int completed, int total, String targetPath) {
                SyncerSyncScreen.this.runOnClient(() -> {
                    if (!SyncerSyncScreen.this.isCurrent(generation)
                            || SyncerSyncScreen.this.state != State.SYNCING) {
                        return;
                    }
                    SyncerSyncScreen.this.applyingPhase = false;
                    SyncerSyncScreen.this.downloadDone = completed;
                    SyncerSyncScreen.this.downloadTotal = total;
                    SyncerSyncScreen.this.currentFile = targetPath == null ? "" : targetPath;
                });
            }

            @Override
            public void onApply(int completed, int total, String targetPath) {
                SyncerSyncScreen.this.runOnClient(() -> {
                    if (!SyncerSyncScreen.this.isCurrent(generation)
                            || SyncerSyncScreen.this.state != State.SYNCING) {
                        return;
                    }
                    SyncerSyncScreen.this.applyingPhase = true;
                    SyncerSyncScreen.this.applyDone = completed;
                    SyncerSyncScreen.this.applyTotal = total;
                    SyncerSyncScreen.this.currentFile = targetPath == null ? "" : targetPath;
                });
            }
        };
        try {
            Thread.ofVirtual().name("syncer-prejoin-apply").start(
                    () -> this.runSync(generation, currentManifest, currentPlan, currentPrevious, data, ad, listener));
        } catch (Throwable t) {
            LOGGER.warn("Could not start Syncer pre-join apply: {}", t.toString());
            this.applyErrorState(
                    Component.translatable("syncer.sync.error.title"),
                    Component.literal(describeError(t)),
                    true);
            this.rebuildWidgets();
        }
    }

    private void runSync(long generation, SyncManifest currentManifest, SyncPlan currentPlan,
                         InstallState currentPrevious, ServerData data, ServerAdvertisement ad,
                         ProgressListener listener) {
        try {
            Path gameDir = FMLPaths.GAMEDIR.get();
            Path modsDir = gameDir.resolve("mods");
            Path configDir = FMLPaths.CONFIGDIR.get();
            Path syncerDir = gameDir.resolve("syncer");
            InstallStateStore stateStore = new InstallStateStore(syncerDir.resolve("state"));
            SyncInstaller installer = new SyncInstaller(modsDir, configDir, syncerDir, stateStore);
            String host = ServerHostParser.parseHost(data.ip);
            InstallOutcome outcome;
            try (SyncHttpClient client = new SyncHttpClient(host, ad.port(), CONNECT_TIMEOUT, REQUEST_TIMEOUT)) {
                outcome = installer.apply(currentManifest, currentPlan, currentPrevious, client::download, listener);
            }
            this.runOnClient(() -> {
                if (!this.isCurrent(generation) || this.state != State.SYNCING) {
                    return;
                }
                SyncerPreJoin.markRestartRequired();
                this.lastOutcome = outcome;
                this.state = State.SUCCESS;
                this.rebuildWidgets();
            });
        } catch (Throwable t) {
            LOGGER.warn("Syncer pre-join sync failed: {}", t.toString());
            this.runOnClient(() -> {
                if (!this.isCurrent(generation) || this.state != State.SYNCING) {
                    return;
                }
                this.applyErrorState(
                        Component.translatable("syncer.sync.error.title"),
                        Component.literal(describeError(t)),
                        true);
                this.rebuildWidgets();
            });
        }
    }

    private void applyErrorState(Component heading, Component message, boolean allowRetry) {
        this.state = State.ERROR;
        this.errorHeading = heading;
        this.errorMessage = message;
        this.errorAllowsRetry = allowRetry;
    }

    private void continueJoin() {
        if (this.state == State.SYNCING) {
            return;
        }
        JoinMultiplayerScreen joinScreen = this.joinParent();
        if (joinScreen == null) {
            this.leaveToParent();
            return;
        }
        boolean wasUnsupported = this.state == State.UNSUPPORTED;
        this.cancelled = true;
        this.abortActiveCheck();
        try {
            ((SyncerJoinMultiplayerScreen) joinScreen).syncer$joinBypassingSync(this.serverData);
        } catch (Throwable t) {
            LOGGER.warn("Could not continue vanilla join for Syncer server: {}", t.toString());
            this.cancelled = false;
            if (this.minecraft != null && this.minecraft.screen == this) {
                this.applyErrorState(
                        Component.translatable("syncer.sync.error.title"),
                        Component.literal(describeError(t)),
                        !wasUnsupported);
                this.rebuildWidgets();
            }
        }
    }

    private void leaveToParent() {
        this.cancelled = true;
        this.jobGeneration++;
        this.abortActiveCheck();
        if (this.minecraft == null) {
            return;
        }
        Screen target = this.parent != null ? this.parent : new TitleScreen();
        this.minecraft.setScreen(target);
    }

    private JoinMultiplayerScreen joinParent() {
        return this.parent instanceof JoinMultiplayerScreen joinScreen ? joinScreen : null;
    }

    private boolean isCurrent(long generation) {
        return !this.cancelled
                && generation == this.jobGeneration
                && this.minecraft != null
                && this.minecraft.screen == this;
    }

    private void runOnClient(Runnable task) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null) {
            return;
        }
        try {
            minecraft.execute(task);
        } catch (Throwable t) {
            LOGGER.warn("Could not schedule Syncer UI update: {}", t.toString());
        }
    }

    private static String describeError(Throwable throwable) {
        if (throwable == null) {
            return "Unknown error";
        }
        String message = throwable.getMessage();
        StringBuilder result = new StringBuilder(message != null && !message.isBlank()
                ? message
                : throwable.getClass().getSimpleName());
        Throwable cause = throwable.getCause();
        if (cause != null && cause != throwable) {
            String causeMessage = cause.getMessage();
            String part = causeMessage != null && !causeMessage.isBlank()
                    ? causeMessage
                    : cause.getClass().getSimpleName();
            if (!result.toString().contains(part)) {
                result.append(" (").append(part).append(')');
            }
        }
        return result.toString();
    }

    private static final class ActionList extends ObjectSelectionList<ActionList.ActionEntry> {
        private final int rowWidth;

        private ActionList(Minecraft minecraft, int width, int height, int y, int itemHeight,
                           Font font, List<PlannedAction> actions) {
            super(minecraft, width, height, y, itemHeight);
            this.rowWidth = Math.max(120, Math.min(430, width - 40));
            for (PlannedAction action : actions) {
                this.addEntry(new ActionEntry(font, action));
            }
        }

        @Override
        public int getRowWidth() {
            return this.rowWidth;
        }

        private static final class ActionEntry extends ObjectSelectionList.Entry<ActionEntry> {
            private final Font font;
            private final Component line;
            private final int color;

            private ActionEntry(Font font, PlannedAction action) {
                this.font = font;
                String actionLabel = switch (action.type()) {
                    case INSTALL -> Component.translatable("syncer.sync.action.install").getString();
                    case REPLACE -> Component.translatable("syncer.sync.action.replace").getString();
                    case REMOVE -> Component.translatable("syncer.sync.action.remove").getString();
                };
                String kindLabel = action.kind() == FileKind.MOD
                        ? Component.translatable("syncer.sync.kind.mod").getString()
                        : Component.translatable("syncer.sync.kind.config").getString();
                String sizeText = action.type() == ActionType.REMOVE
                        ? Component.translatable("syncer.sync.size.none").getString()
                        : ByteFormat.formatBytes(action.size());
                this.line = Component.translatable(
                        "syncer.sync.action.entry",
                        actionLabel,
                        kindLabel,
                        action.displayName(),
                        action.targetPath(),
                        sizeText);
                this.color = switch (action.type()) {
                    case REMOVE -> 0xFF8080;
                    case REPLACE -> 0xFFFF77;
                    case INSTALL -> COLOR_TEXT;
                };
            }

            @Override
            public void render(GuiGraphics graphics, int index, int rowTop, int rowLeft, int rowWidth,
                               int rowHeight, int mouseX, int mouseY, boolean hovered, float partialTick) {
                if (hovered) {
                    graphics.fill(rowLeft, rowTop, rowLeft + rowWidth, rowTop + rowHeight, 0x30FFFFFF);
                }
                String text = this.font.plainSubstrByWidth(this.line.getString(), Math.max(20, rowWidth - 4));
                graphics.drawString(this.font, text, rowLeft + 2, rowTop + 4, this.color, false);
            }

            @Override
            public Component getNarration() {
                return this.line;
            }
        }
    }
}
