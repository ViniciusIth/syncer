package dev.viniciusith.syncer.client;

import dev.viniciusith.syncer.core.ServerAdvertisement;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Entry point for the pre-join sync flow and the in-memory pending-restart
 * guard. The restart flag intentionally lasts only for the current game session.
 */
public final class SyncerPreJoin {
    private static final AtomicBoolean RESTART_REQUIRED = new AtomicBoolean(false);

    private SyncerPreJoin() {
    }

    public static void markRestartRequired() {
        RESTART_REQUIRED.set(true);
    }

    public static boolean isRestartRequired() {
        return RESTART_REQUIRED.get();
    }

    /**
     * Intercepts a vanilla join attempt for servers advertising Syncer.
     *
     * @return {@code true} if the join was intercepted and vanilla joining must be cancelled
     */
    public static boolean interceptJoin(Screen joinScreen, ServerData serverData) {
        if (joinScreen == null || serverData == null) {
            return false;
        }
        if (!(serverData instanceof SyncerServerData syncerData)) {
            return false;
        }
        ServerAdvertisement advertisement = syncerData.syncer$getAdvertisement();
        if (advertisement == null) {
            return false;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null) {
            return false;
        }
        if (RESTART_REQUIRED.get()) {
            minecraft.setScreen(new SyncerRestartRequiredScreen(joinScreen));
        } else {
            minecraft.setScreen(new SyncerSyncScreen(joinScreen, serverData, advertisement));
        }
        return true;
    }
}
