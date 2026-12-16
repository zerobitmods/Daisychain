package com.daisychain.block;

/** Width and depth in model pixels, measured inward from the machine. Shared with the selection outline. */
public record MixedCollar(float width, float start, float end) {
    public static final MixedCollar BASE = new MixedCollar(8.4f, 0, 1.15f);
    public static final MixedCollar FIRST = new MixedCollar(5.3f, BASE.end, 1.9f);
    public static final MixedCollar MIDDLE = new MixedCollar(7.2f, FIRST.end, 3);
    public static final MixedCollar SECOND = new MixedCollar(5.1f, MIDDLE.end, 3.75f);
    public static final MixedCollar NECK = new MixedCollar(6, SECOND.end, 4.5f);
    static final java.util.List<MixedCollar> PROFILE = java.util.List.of(BASE, FIRST, MIDDLE, SECOND, NECK);
}
