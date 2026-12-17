package com.daisychain.net;

import com.daisychain.block.PipeDataBlockEntity;
import net.minecraft.network.FriendlyByteBuf;

/** The server takes the position, side and settings from the open menu. */
public record RenameChannelPayload(int containerId, byte channel, String name) {
    public void encode(FriendlyByteBuf buf) {
        buf.writeVarInt(containerId);
        buf.writeByte(channel);
        buf.writeUtf(name, PipeDataBlockEntity.CHANNEL_NAME_LIMIT);
    }

    public static RenameChannelPayload decode(FriendlyByteBuf buf) {
        return new RenameChannelPayload(buf.readVarInt(), buf.readByte(),
                buf.readUtf(PipeDataBlockEntity.CHANNEL_NAME_LIMIT));
    }
}
