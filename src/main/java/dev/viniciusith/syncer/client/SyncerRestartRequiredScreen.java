package dev.viniciusith.syncer.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.List;

/**
 * Shown when a sync was completed earlier in this game session and the player
 * tries to join a Syncer server again before restarting Minecraft.
 */
public final class SyncerRestartRequiredScreen extends Screen {
    private static final int COLOR_TITLE = 0xFFFFFF;
    private static final int COLOR_TEXT = 0xFFFFFF;

    private final Screen parent;

    public SyncerRestartRequiredScreen(Screen parent) {
        super(Component.translatable("syncer.sync.restart.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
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
                        button -> this.returnToParent())
                .bounds(this.width / 2 + 5, y, 150, 20)
                .build());
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        graphics.drawCenteredString(this.font, this.title, this.width / 2, 30, COLOR_TITLE);
        int maxWidth = Math.max(120, Math.min(440, this.width - 30));
        int y = 60;
        List<FormattedCharSequence> lines = this.font.split(
                Component.translatable("syncer.sync.restart.message"), maxWidth);
        for (FormattedCharSequence line : lines) {
            graphics.drawCenteredString(this.font, line, this.width / 2, y, COLOR_TEXT);
            y += this.font.lineHeight + 1;
        }
    }

    @Override
    public void onClose() {
        this.returnToParent();
    }

    private void returnToParent() {
        if (this.minecraft == null) {
            return;
        }
        this.minecraft.setScreen(this.parent != null ? this.parent : new TitleScreen());
    }
}
