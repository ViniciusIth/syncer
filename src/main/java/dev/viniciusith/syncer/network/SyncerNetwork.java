package dev.viniciusith.syncer.network;

import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import dev.viniciusith.syncer.client.SyncerClientPayloadBridge;
import dev.viniciusith.syncer.core.ModMode;
import dev.viniciusith.syncer.server.ServerSyncService;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import org.slf4j.Logger;

import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Registers and handles the optional Syncer admin play-phase payloads.
 */
public final class SyncerNetwork {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String VERSION = "1";
    private static final ExecutorService ADMIN_EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "syncer-admin-worker");
        thread.setDaemon(true);
        return thread;
    });

    private SyncerNetwork() {
    }

    public static void register(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar(VERSION).optional();

        registrar.playToServer(
                AdminSnapshotRequestPayload.TYPE,
                AdminSnapshotRequestPayload.STREAM_CODEC,
                SyncerNetwork::handleSnapshotRequest);
        registrar.playToClient(
                AdminSnapshotPayload.TYPE,
                AdminSnapshotPayload.STREAM_CODEC,
                SyncerNetwork::handleSnapshot);

        registrar.playToServer(
                AdminSetModModePayload.TYPE,
                AdminSetModModePayload.STREAM_CODEC,
                SyncerNetwork::handleSetModMode);
        registrar.playToClient(
                AdminModeResultPayload.TYPE,
                AdminModeResultPayload.STREAM_CODEC,
                SyncerNetwork::handleModeResult);
    }

    private static void handleSnapshot(AdminSnapshotPayload payload, IPayloadContext context) {
        if (FMLEnvironment.dist == Dist.CLIENT) {
            SyncerClientPayloadBridge.handleSnapshot(payload, context);
        }
    }

    private static void handleModeResult(AdminModeResultPayload payload, IPayloadContext context) {
        if (FMLEnvironment.dist == Dist.CLIENT) {
            SyncerClientPayloadBridge.handleModeResult(payload, context);
        }
    }

    private static void handleSnapshotRequest(AdminSnapshotRequestPayload payload, IPayloadContext context) {
        runOnMain(context, () -> {
            try {
                if (!hasAdminPermission(context)) {
                    sendSnapshot(context, false, "You do not have permission to view the Syncer admin snapshot.");
                    return;
                }
                Optional<ServerSyncService> service = ServerSyncService.current();
                if (service.isEmpty()) {
                    sendSnapshot(context, false, "Syncer server service is not running.");
                    return;
                }
                ServerSyncService syncService = service.get();
                try {
                    ADMIN_EXECUTOR.execute(() -> {
                        String json;
                        try {
                            json = syncService.adminSnapshotJson();
                        } catch (Throwable t) {
                            LOGGER.warn("Failed to build Syncer admin snapshot: {}", t.toString());
                            sendSnapshot(context, false, "Failed to build the Syncer admin snapshot.");
                            return;
                        }
                        replySnapshot(context, new AdminSnapshotPayload(json));
                    });
                } catch (Throwable t) {
                    LOGGER.warn("Could not schedule Syncer admin snapshot work: {}", t.toString());
                    sendSnapshot(context, false, "Failed to build the Syncer admin snapshot.");
                }
            } catch (Throwable t) {
                LOGGER.warn("Failed to handle Syncer admin snapshot request: {}", t.toString());
                sendSnapshot(context, false, "Failed to build the Syncer admin snapshot.");
            }
        }, "Syncer admin snapshot request");
    }

    private static void sendSnapshot(IPayloadContext context, boolean authorized, String message) {
        JsonObject object = new JsonObject();
        object.addProperty("authorized", authorized);
        object.addProperty("message", message);
        replySnapshot(context, new AdminSnapshotPayload(object.toString()));
    }

    private static void replySnapshot(IPayloadContext context, AdminSnapshotPayload payload) {
        runOnMain(context, () -> {
            try {
                context.reply(payload);
            } catch (Throwable t) {
                LOGGER.warn("Failed to reply with Syncer admin snapshot: {}", t.toString());
            }
        }, "Syncer admin snapshot reply");
    }

    private static void handleSetModMode(AdminSetModModePayload payload, IPayloadContext context) {
        String fileName = payload.fileName() == null ? "" : payload.fileName();
        boolean sync = payload.sync();
        runOnMain(context, () -> {
            try {
                if (!hasAdminPermission(context)) {
                    replyResult(context, new AdminModeResultPayload(
                            false, fileName, sync,
                            "You do not have permission to change Syncer mod modes."));
                    return;
                }
                Optional<ServerSyncService> service = ServerSyncService.current();
                if (service.isEmpty()) {
                    replyResult(context, new AdminModeResultPayload(
                            false, fileName, sync, "Syncer server service is not running."));
                    return;
                }
                ServerSyncService syncService = service.get();
                try {
                    ADMIN_EXECUTOR.execute(() -> {
                        ModMode mode = sync ? ModMode.SYNC : ModMode.SERVER_ONLY;
                        AdminModeResultPayload result;
                        try {
                            syncService.setModMode(fileName, mode);
                            result = new AdminModeResultPayload(
                                    true, fileName, sync,
                                    "Set " + fileName + " to " + mode.jsonName() + ".");
                        } catch (Exception e) {
                            result = new AdminModeResultPayload(
                                    false, fileName, sync, errorMessage(e));
                        } catch (Throwable t) {
                            LOGGER.warn("Failed to handle Syncer admin mode toggle for '{}': {}",
                                    fileName, t.toString());
                            result = new AdminModeResultPayload(
                                    false, fileName, sync, "Failed to update Syncer mod mode.");
                        }
                        replyResult(context, result);
                    });
                } catch (Throwable t) {
                    LOGGER.warn("Could not schedule Syncer admin mode toggle for '{}': {}",
                            fileName, t.toString());
                    replyResult(context, new AdminModeResultPayload(
                            false, fileName, sync, "Failed to update Syncer mod mode."));
                }
            } catch (Throwable t) {
                LOGGER.warn("Failed to handle Syncer admin mode toggle for '{}': {}", fileName, t.toString());
                replyResult(context, new AdminModeResultPayload(
                        false, fileName, sync, "Failed to update Syncer mod mode."));
            }
        }, "Syncer admin mode toggle for '" + fileName + "'");
    }

    private static void runOnMain(IPayloadContext context, Runnable task, String label) {
        try {
            context.enqueueWork(task);
        } catch (Throwable t) {
            LOGGER.warn("Failed to schedule {} on the main thread: {}", label, t.toString());
        }
    }

    private static boolean hasAdminPermission(IPayloadContext context) {
        Player player = context.player();
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return false;
        }
        return serverPlayer.hasPermissions(ServerSyncService.adminPermissionLevel());
    }

    private static void replyResult(IPayloadContext context, AdminModeResultPayload payload) {
        runOnMain(context, () -> {
            try {
                context.reply(payload);
            } catch (Throwable t) {
                LOGGER.warn("Failed to reply with Syncer admin mode result: {}", t.toString());
            }
        }, "Syncer admin mode result reply");
    }

    private static String errorMessage(Throwable t) {
        String message = t.getMessage();
        if (message == null || message.isBlank()) {
            return t.getClass().getSimpleName();
        }
        return message;
    }
}
