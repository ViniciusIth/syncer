package dev.viniciusith.syncer.network;

import io.netty.handler.codec.EncoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;

import java.nio.charset.StandardCharsets;

/**
 * Bounded payload codecs used by the Syncer admin payloads.
 *
 * <p>Vanilla's {@code ByteBufCodecs.STRING_UTF8} is capped at 32767 characters,
 * which is too small for an admin snapshot. These helpers encode strings as a
 * length-prefixed UTF-8 byte array and enforce explicit byte bounds on both
 * encode and decode.</p>
 */
final class PayloadCodecs {
    static final StreamCodec<FriendlyByteBuf, Boolean> BOOL = new StreamCodec<>() {
        @Override
        public Boolean decode(FriendlyByteBuf buf) {
            return buf.readBoolean();
        }

        @Override
        public void encode(FriendlyByteBuf buf, Boolean value) {
            buf.writeBoolean(Boolean.TRUE.equals(value));
        }
    };

    private PayloadCodecs() {
    }

    static StreamCodec<FriendlyByteBuf, String> boundedUtf8(int maxBytes) {
        return new StreamCodec<>() {
            @Override
            public String decode(FriendlyByteBuf buf) {
                byte[] bytes = FriendlyByteBuf.readByteArray(buf, maxBytes);
                return new String(bytes, StandardCharsets.UTF_8);
            }

            @Override
            public void encode(FriendlyByteBuf buf, String value) {
                if (value == null) {
                    throw new EncoderException("String payload value must not be null");
                }
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                if (bytes.length > maxBytes) {
                    throw new EncoderException(
                            "UTF-8 string payload value of " + bytes.length
                                    + " bytes exceeds maximum of " + maxBytes + " bytes");
                }
                FriendlyByteBuf.writeByteArray(buf, bytes);
            }
        };
    }
}
