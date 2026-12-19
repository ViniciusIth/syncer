package dev.viniciusith.syncer.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * Client-to-server request to change a server mod's sync mode.
 */
public record AdminSetModModePayload(String fileName, boolean sync) implements CustomPacketPayload {
    /** A validated jar file name is at most 255 chars; allow generous UTF-8 headroom while staying under 32 KiB. */
    private static final int MAX_FILE_NAME_BYTES = 1024;

    public static final Type<AdminSetModModePayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("syncer", "admin_set_mod_mode"));

    public static final StreamCodec<FriendlyByteBuf, AdminSetModModePayload> STREAM_CODEC =
            StreamCodec.composite(
                    PayloadCodecs.boundedUtf8(MAX_FILE_NAME_BYTES), AdminSetModModePayload::fileName,
                    PayloadCodecs.BOOL, AdminSetModModePayload::sync,
                    AdminSetModModePayload::new);

    @Override
    public Type<AdminSetModModePayload> type() {
        return TYPE;
    }
}
