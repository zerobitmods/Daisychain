package com.daisychain.net;

import net.minecraft.network.FriendlyByteBuf;

/** The server takes the position, side and settings from the open menu. */
public record CopyChannelPayload(int containerId, byte source, byte target, boolean replace) {
    public void encode(FriendlyByteBuf buf) {
        buf.writeVarInt(containerId);
        buf.writeByte(source);
        buf.writeByte(target);
        buf.writeBoolean(replace);
    }

    public static CopyChannelPayload decode(FriendlyByteBuf buf) {
        return new CopyChannelPayload(buf.readVarInt(), buf.readByte(), buf.readByte(), buf.readBoolean());
    }
}
