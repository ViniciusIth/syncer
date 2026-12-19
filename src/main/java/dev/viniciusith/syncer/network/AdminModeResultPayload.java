package dev.viniciusith.syncer.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * Server-to-client result of an admin mod mode toggle request.
 */
public record AdminModeResultPayload(boolean success, String fileName, boolean sync, String message)
        implements CustomPacketPayload {
    private static final int MAX_FILE_NAME_BYTES = 1024;
    private static final int MAX_MESSAGE_BYTES = 16 * 1024;

    public static final Type<AdminModeResultPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("syncer", "admin_mode_result"));

    public static final StreamCodec<FriendlyByteBuf, AdminModeResultPayload> STREAM_CODEC =
            StreamCodec.composite(
                    PayloadCodecs.BOOL, AdminModeResultPayload::success,
                    PayloadCodecs.boundedUtf8(MAX_FILE_NAME_BYTES), AdminModeResultPayload::fileName,
                    PayloadCodecs.BOOL, AdminModeResultPayload::sync,
                    PayloadCodecs.boundedUtf8(MAX_MESSAGE_BYTES), AdminModeResultPayload::message,
                    AdminModeResultPayload::new);

    @Override
    public Type<AdminModeResultPayload> type() {
        return TYPE;
    }
}
