package dev.viniciusith.syncer.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * Server-to-client JSON admin snapshot. The JSON is capped well below vanilla's
 * 1 MiB clientbound custom payload limit.
 */
public record AdminSnapshotPayload(String json) implements CustomPacketPayload {
    /** Maximum UTF-8 JSON size for a snapshot (900 KiB). */
    public static final int MAX_JSON_BYTES = 900 * 1024;

    public static final Type<AdminSnapshotPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("syncer", "admin_snapshot"));

    public static final StreamCodec<FriendlyByteBuf, AdminSnapshotPayload> STREAM_CODEC =
            PayloadCodecs.boundedUtf8(MAX_JSON_BYTES)
                    .map(AdminSnapshotPayload::new, AdminSnapshotPayload::json);

    @Override
    public Type<AdminSnapshotPayload> type() {
        return TYPE;
    }
}
