package com.daisychain.client;

import com.daisychain.block.MixedCollar;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.joml.Vector3f;
import org.joml.Vector3fc;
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
            Vector3fc[] vertices = {q.position0(), q.position1(), q.position2(), q.position3()};
            float min = 16, max = 0;
            for (Vector3fc vertex : vertices) {
                float d = depth(vertex.get(axis), flip);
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

    private static float depth(float coordinate, boolean flip) {
        float position = coordinate * 16;
        return flip ? 16 - position : position;
    }

    private static BakedQuad map(BakedQuad q, int axis, boolean flip, float width, float start, float end,
                                 MixedCollar part) {
        Vector3f[] vertices = {new Vector3f(q.position0()), new Vector3f(q.position1()),
                new Vector3f(q.position2()), new Vector3f(q.position3())};
        for (Vector3f vertex : vertices) {
            for (int a = 0; a < 3; a++) {
                float coordinate = vertex.get(a);
                float pos;
                if (a == axis) {
                    float t = (depth(coordinate, flip) - start) / (end - start);
                    float d = part.start() + t * (part.end() - part.start());
                    pos = (flip ? 16 - d : d) / 16;
                } else {
                    pos = 0.5f + (coordinate - 0.5f) * part.width() / width;
                }
                vertex.setComponent(a, pos);
            }
        }
        return new BakedQuad(vertices[0], vertices[1], vertices[2], vertices[3],
                q.packedUV0(), q.packedUV1(), q.packedUV2(), q.packedUV3(), q.direction(),
                q.materialInfo(), q.bakedNormals(), q.bakedColors());
    }
}
