package com.daisychain.net;

import com.daisychain.Daisychain;
import com.daisychain.block.PipeDataBlockEntity;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** The server takes the position and side from the open menu. Empty text removes a name. */
public record RenameChannelPayload(int containerId, byte channel, String name) implements CustomPacketPayload {
    public static final Type<RenameChannelPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(Daisychain.MOD_ID, "rename_channel"));
    public static final StreamCodec<ByteBuf, RenameChannelPayload> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.VAR_INT, RenameChannelPayload::containerId,
            ByteBufCodecs.BYTE, RenameChannelPayload::channel,
            ByteBufCodecs.stringUtf8(PipeDataBlockEntity.CHANNEL_NAME_LIMIT), RenameChannelPayload::name,
            RenameChannelPayload::new);

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
