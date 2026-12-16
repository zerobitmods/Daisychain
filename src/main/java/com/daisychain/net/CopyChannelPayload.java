package com.daisychain.net;

import com.daisychain.Daisychain;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** The server takes the position and side from the open menu. Never accept settings from the client. */
public record CopyChannelPayload(int containerId, byte source, byte target, boolean replace) implements CustomPacketPayload {
    public static final Type<CopyChannelPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(Daisychain.MOD_ID, "copy_channel"));
    public static final StreamCodec<ByteBuf, CopyChannelPayload> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.VAR_INT, CopyChannelPayload::containerId,
            ByteBufCodecs.BYTE, CopyChannelPayload::source,
            ByteBufCodecs.BYTE, CopyChannelPayload::target,
            ByteBufCodecs.BOOL, CopyChannelPayload::replace,
            CopyChannelPayload::new);

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
