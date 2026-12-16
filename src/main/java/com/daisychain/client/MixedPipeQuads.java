package com.daisychain.client;

import com.daisychain.block.MixedCollar;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.core.Direction;

import java.util.ArrayList;
import java.util.List;

/** Reuse each baked Extract piece, including resource-pack sprites, UVs, normals and per-side line tints.
 * All three Extract variants share the first 4.5 pixels. Leave their distinct shafts and cores intact.
 * Runs on a model cache miss only. */
final class MixedPipeQuads {
    private MixedPipeQuads() {}

    static List<BakedQuad> step(Direction outward, List<BakedQuad> original, List<BakedQuad> front) {
        int axis = outward.getAxis().ordinal();
        boolean flip = outward.getAxisDirection() == Direction.AxisDirection.POSITIVE;
        List<BakedQuad> result = new ArrayList<>(original.size() + 24);
        // The middle flange faces the machine but is inside the block, so it must never be culled.
        for (BakedQuad q : front) {
            result.add(map(q, axis, flip, 8, 0, 1.5f, MixedCollar.MIDDLE));
        }
        for (BakedQuad q : original) {
            int[] vertices = q.getVertices();
            float min = 16, max = 0;
            for (int i = axis; i < vertices.length; i += vertices.length / 4) {
                float d = depth(vertices[i], flip);
                min = Math.min(min, d);
                max = Math.max(max, d);
            }
            if (max <= 1.5f) {
                result.add(map(q, axis, flip, 8, 0, 1.5f, MixedCollar.BASE));
                if (max > 0) result.add(map(q, axis, flip, 8, 0, 1.5f, MixedCollar.MIDDLE));
            } else if (min < 2.5f) {
                result.add(map(q, axis, flip, 5, 1.5f, 2.5f, MixedCollar.FIRST));
                result.add(map(q, axis, flip, 5, 1.5f, 2.5f, MixedCollar.SECOND));
            } else if (min < MixedCollar.NECK.end()) {
                result.add(map(q, axis, flip, 6, 2.5f, 4.5f, MixedCollar.NECK));
            } else {
                result.add(q);
            }
        }
        return result;
    }

    private static float depth(int bits, boolean flip) {
        float position = Float.intBitsToFloat(bits) * 16;
        return flip ? 16 - position : position;
    }

    private static BakedQuad map(BakedQuad q, int axis, boolean flip, float width, float start, float end,
                                 MixedCollar part) {
        int[] vertices = q.getVertices().clone();
        for (int i = 0; i < vertices.length; i += vertices.length / 4) {
            for (int a = 0; a < 3; a++) {
                int bits = vertices[i + a];
                float pos;
                if (a == axis) {
                    float t = (depth(bits, flip) - start) / (end - start);
                    float d = part.start() + t * (part.end() - part.start());
                    pos = (flip ? 16 - d : d) / 16;
                } else {
                    pos = 0.5f + (Float.intBitsToFloat(bits) - 0.5f) * part.width() / width;
                }
                vertices[i + a] = Float.floatToRawIntBits(pos);
            }
        }
        return new BakedQuad(vertices, q.getTintIndex(), q.getDirection(), q.getSprite(), q.isShade(),
                q.hasAmbientOcclusion());
    }
}
