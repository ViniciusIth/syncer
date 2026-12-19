package dev.viniciusith.syncer.client;

import com.mojang.logging.LogUtils;
import dev.viniciusith.syncer.network.AdminModeResultPayload;
import dev.viniciusith.syncer.network.AdminSnapshotPayload;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.slf4j.Logger;

/**
 * Client-only entry point for Syncer admin payloads received from the server.
 * Network handlers call into this class on the main thread only when the
 * client distribution is active.
 */
public final class SyncerClientPayloadBridge {
    private static final Logger LOGGER = LogUtils.getLogger();

    private SyncerClientPayloadBridge() {
    }

    public static void handleSnapshot(AdminSnapshotPayload payload, IPayloadContext context) {
        String json = payload == null ? null : payload.json();
        try {
            context.enqueueWork(() -> applySnapshot(json));
        } catch (Throwable t) {
            LOGGER.warn("Could not schedule Syncer admin snapshot handling: {}", t.toString());
        }
    }

    public static void handleModeResult(AdminModeResultPayload payload, IPayloadContext context) {
        if (payload == null) {
            return;
        }
        try {
            context.enqueueWork(() -> applyModeResult(payload));
        } catch (Throwable t) {
            LOGGER.warn("Could not schedule Syncer admin mode result handling: {}", t.toString());
        }
    }

    private static void applySnapshot(String json) {
        Minecraft minecraft = Minecraft.getInstance();
        SyncerAdminScreen screen = minecraft != null && minecraft.screen instanceof SyncerAdminScreen adminScreen
                ? adminScreen
                : null;
        try {
            SyncerAdminSnapshot snapshot = SyncerAdminSnapshot.parse(json);
            if (screen != null) {
                screen.onSnapshot(snapshot);
            }
        } catch (RuntimeException e) {
            LOGGER.warn("Malformed Syncer admin snapshot JSON: {}", e.toString());
            if (screen != null) {
                screen.onSnapshotParseError(describe(e));
            }
        } catch (Throwable t) {
            LOGGER.warn("Failed to handle Syncer admin snapshot: {}", t.toString());
            if (screen != null) {
                screen.onSnapshotParseError(describe(t));
            }
        }
    }

    private static void applyModeResult(AdminModeResultPayload payload) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft != null && minecraft.screen instanceof SyncerAdminScreen screen) {
            screen.onModeResult(payload);
        } else {
            LOGGER.debug("Ignoring Syncer admin mode result for '{}' with no admin screen open",
                    payload.fileName());
        }
    }

    private static String describe(Throwable throwable) {
        if (throwable == null) {
            return "Unknown error";
        }
        String message = throwable.getMessage();
        return message == null || message.isBlank()
                ? throwable.getClass().getSimpleName()
                : message;
    }
}
