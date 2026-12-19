package dev.viniciusith.syncer.client;

import net.neoforged.fml.ModContainer;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;

/**
 * Client-only bootstrap. Registered from the main mod constructor only on the
 * client distribution, so this class (and its Minecraft client references)
 * are never loaded on dedicated servers.
 */
public final class SyncerClientBootstrap {
    private SyncerClientBootstrap() {
    }

    public static void init(ModContainer container) {
        container.registerExtensionPoint(IConfigScreenFactory.class,
                (modContainer, parent) -> new SyncerAdminScreen(parent));
    }
}
