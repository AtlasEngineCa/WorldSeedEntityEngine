package ca.atlasengine.multipart.model_bones;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.ModelMath;
import org.junit.jupiter.api.Test;
import java.util.Random;
import static org.junit.jupiter.api.Assertions.assertEquals;

class BoneTransformTest {
    @Test
    void deepHierarchyMatchesRecursiveEulerTransformsIncludingMirroredNonuniformScale() {
        Random random = new Random(837144);
        for (int sample = 0; sample < 1000; sample++) {
            Point expected = point(random, 10), original = expected;
            BoneTransform combined = null;
            for (int depth = 0; depth < 12; depth++) {
                Point rotation = point(random, 180), scale = point(random, 1.5);
                Point pivot = point(random, 10), translation = point(random, 2);
                expected = ModelMath.rotate(expected.sub(pivot).mul(scale), rotation).add(pivot).add(translation);
                BoneTransform local = new BoneTransform();
                local.set(rotation, scale, pivot, translation);
                if (combined != null) {
                    BoneTransform next = new BoneTransform();
                    local.multiply(combined, next);
                    combined = next;
                } else combined = local;
            }
            assertPoint(expected, combined.apply(original), 1e-9);
        }
    }
    static void assertPoint(Point expected, Point actual, double epsilon) {
        assertEquals(expected.x(), actual.x(), epsilon);
        assertEquals(expected.y(), actual.y(), epsilon);
        assertEquals(expected.z(), actual.z(), epsilon);
    }
    private static Point point(Random random, double range) {
        return new Vec((random.nextDouble() * 2 - 1) * range,
                (random.nextDouble() * 2 - 1) * range, (random.nextDouble() * 2 - 1) * range);
    }
}
