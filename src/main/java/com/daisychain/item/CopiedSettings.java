package com.daisychain.item;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;

/**
 * What a Settings Copier holds: one side's settings (data component daisychain:copied_settings).
 * insert = insert side settings, otherwise pull side settings. pipe = the block id it was copied from, so settings
 * only paste onto the same pipe type. settings = the values as written by PipeDataBlockEntity.copySide.
 * The tag is never changed after creation (data components must stay unchanged); readers only call getters.
 * The server checks every value again when pasting, because a creative player can put anything on an item.
 */
public record CopiedSettings(boolean insert, String pipe, CompoundTag settings) {
    public static final Codec<CopiedSettings> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Codec.BOOL.fieldOf("insert").forGetter(CopiedSettings::insert),
            Codec.STRING.fieldOf("pipe").forGetter(CopiedSettings::pipe),
            CompoundTag.CODEC.fieldOf("settings").forGetter(CopiedSettings::settings)
    ).apply(instance, CopiedSettings::new));

    public static final StreamCodec<ByteBuf, CopiedSettings> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.BOOL, CopiedSettings::insert,
            ByteBufCodecs.STRING_UTF8, CopiedSettings::pipe,
            ByteBufCodecs.COMPOUND_TAG, CopiedSettings::settings,
            CopiedSettings::new);

    /**
     * Sub-tags per resource (step 31); copies made before that hold one resource's values at the top. "Chemicals" since
     * step 178 (chemical filters), as PipeDataBlockEntity writes it.
     */
    private static final String[] RESOURCE_KEYS = {"Items", "Fluids", "Energy", "Chemicals"};

    /** Number of filter entries held, all resources together (for the tooltip and messages). */
    public int filterEntries() {
        int count = settings.getListOrEmpty("Filter").size();
        for (String key : RESOURCE_KEYS) {
            count += settings.getCompoundOrEmpty(key).getListOrEmpty("Filter").size();
        }
        return count;
    }

    /** Filter mode of the first held filter with entries (for the tooltip): true = Deny. */
    public boolean filterDenies() {
        for (String key : RESOURCE_KEYS) {
            CompoundTag part = settings.getCompoundOrEmpty(key);
            if (!part.getListOrEmpty("Filter").isEmpty()) {
                return part.getBooleanOr("Deny", false);
            }
        }
        return settings.getBooleanOr("Deny", false);
    }

    /** Upgrade level held by pull side settings (0 = none). */
    public int upgradeLevel() {
        return insert ? 0 : settings.getByteOr("Upgrade", (byte) 0);
    }
}
