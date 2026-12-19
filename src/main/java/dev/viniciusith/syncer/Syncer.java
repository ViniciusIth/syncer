package dev.viniciusith.syncer;

import com.mojang.logging.LogUtils;
import dev.viniciusith.syncer.network.SyncerNetwork;
import dev.viniciusith.syncer.server.ServerSyncService;
import dev.viniciusith.syncer.server.SyncerCommands;
import dev.viniciusith.syncer.client.SyncerClientBootstrap;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import org.slf4j.Logger;

// The value here should match an entry in the META-INF/neoforge.mods.toml file
@Mod(Syncer.MODID)
public class Syncer
{
    // Define mod id in a common place for everything to reference
    public static final String MODID = "syncer";
    // Directly reference a slf4j logger
    private static final Logger LOGGER = LogUtils.getLogger();

    // The constructor for the mod class is the first code that is run when your mod is loaded.
    // FML will recognize some parameter types like IEventBus or ModContainer and pass them in automatically.
    public Syncer(IEventBus modEventBus, ModContainer modContainer)
    {
        // Register our mod's ModConfigSpec so that FML can create and load the config file for us
        modContainer.registerConfig(ModConfig.Type.COMMON, SyncerConfig.SPEC);

        // Register the client-only admin config screen provider (kept out of the dedicated server).
        if (FMLEnvironment.dist == Dist.CLIENT) {
            SyncerClientBootstrap.init(modContainer);
        }

        // Network payloads are registered on the mod event bus.
        modEventBus.addListener((RegisterPayloadHandlersEvent event) -> SyncerNetwork.register(event));

        // Game bus listeners for commands and server lifecycle. The Syncer server
        // service (sync endpoint, syncer/ layout, LAN advertisement) is dedicated-server only.
        NeoForge.EVENT_BUS.addListener((RegisterCommandsEvent event) -> SyncerCommands.register(event));
        NeoForge.EVENT_BUS.addListener((ServerStartingEvent event) -> {
            if (event.getServer().isDedicatedServer()) {
                ServerSyncService.start();
            }
        });
        NeoForge.EVENT_BUS.addListener((ServerStoppingEvent event) -> {
            if (event.getServer().isDedicatedServer() && ServerSyncService.current().isPresent()) {
                ServerSyncService.stop();
            }
        });
    }
}
