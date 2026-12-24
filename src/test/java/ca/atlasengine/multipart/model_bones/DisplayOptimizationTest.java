package ca.atlasengine.multipart.model_bones;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.*;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.metadata.display.ItemDisplayMeta;
import net.minestom.server.network.packet.server.SendablePacket;
import net.minestom.server.network.packet.server.play.*;
import ca.atlasengine.multipart.*;
import ca.atlasengine.multipart.model_bones.display_entity.ModelBonePartDisplay;
import org.junit.jupiter.api.*;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class DisplayOptimizationTest {
    @BeforeAll static void start() { MinecraftServer.init(); }
    @AfterAll static void stop() { MinecraftServer.stopCleanly(); }

    static class Model extends GenericModelImpl {
        @Override public String getId() { return "optimization-test"; }
        @Override public Point getOffset(String name) { return new Vec(3, -2, 5); }
        @Override public Point getDiff(String name) { return new Vec(0.5, 1, -2); }
        void add(ModelBonePartDisplay bone) { parts.put(bone.getName(), bone); viewableBones.add(bone); }
    }

    @Test void displayRotationOnlySendsChangedWireAnglesAndNoHeadPackets() {
        var model = new Model();
        List<SendablePacket> packets = new ArrayList<>();
        var entity = new BoneEntity(EntityType.ITEM_DISPLAY, model, "bone") {
            @Override public void sendPacketToViewers(SendablePacket packet) { packets.add(packet); }
        };
        entity.setView(10f, 0);
        entity.setView(10.1f, 0); // same encoded byte
        assertEquals(1, packets.size());
        entity.setView(12f, 0);
        entity.setView(12f, 2f);
        assertEquals(3, packets.size());
        assertTrue(packets.stream().allMatch(EntityRotationPacket.class::isInstance));
        assertEquals(12f, entity.getPosition().yaw()); // retain full server precision
        assertEquals(2f, entity.getPosition().pitch());
    }

    @Test void fusedPoseMatchesVanillaMatrixOrderAcrossScaleChangesAndRotationWrap() {
        var model = new Model();
        model.setGlobalRotationInTransform(true);
        model.setPosition(Pos.ZERO);
        final Point[] animatedScale = {Vec.ONE};
        var bone = new ModelBonePartDisplay(new Vec(1, 2, -1), "bone", new Vec(27, -39, 18), model, 1) {
            @Override public Point getPropagatedScale() { return animatedScale[0]; }
        };
        model.add(bone);
        var meta = (ItemDisplayMeta) bone.getEntity().getEntityMeta();
        Point vertex = new Vec(-1, 0.7, 1.2);
        for (Point s : List.of(Vec.ONE, new Vec(2, 0.5, -1), new Vec(3))) {
            animatedScale[0] = s;
            for (double yaw : new double[]{0, 35, 179.9, 180.1, 359.9, -180.1}) {
                model.setGlobalRotation(yaw, 23);
                model.draw();
                Point translation = bone.applyTransform(bone.getOffset()).div(4);
                Quaternion local = bone.worldRotation();
                Point expected = model.getGlobalDisplayRotation().transform(translation.add(local.transform(vertex).mul(s)));
                Point actual = quaternion(meta.getLeftRotation()).transform(
                        quaternion(meta.getRightRotation()).transform(vertex).mul(meta.getScale())).add(meta.getTranslation());
                BoneTransformTest.assertPoint(expected, actual, 2e-6);
                assertEquals(0, bone.getEntity().getPosition().yaw());
                assertEquals(1, meta.getTransformationInterpolationDuration());
            }
        }
        assertThrows(IllegalStateException.class, () -> model.setGlobalRotationInTransform(false));
        model.destroy();
    }

    @Test void oneTickDefaultBoundsInterruptedInterpolationJointAndPositionError() {
        var model = new Model();
        var bone = new ModelBonePartDisplay(Vec.ZERO, "bone", Vec.ZERO, model, 1);
        model.add(bone);
        var meta = (ItemDisplayMeta) bone.getEntity().getEntityMeta();
        int duration = meta.getTransformationInterpolationDuration();
        assertEquals(1, duration);
        double[] ordinary = rotatingJointErrors(duration);
        double[] interrupted = rotatingJointErrors(2);
        // Connected endpoints alone are insufficient. Sample the rotating parent's endpoint
        // and independently translated child's origin between ticks, against authored motion.
        assertEquals(0.12435031315742136, ordinary[0], 1e-9);
        assertEquals(0.12435031315742136, ordinary[1], 1e-9);
        assertTrue(ordinary[0] < interrupted[0] / 7);
        assertTrue(ordinary[1] < interrupted[1] / 15);
        assertTrue(ordinary[0] > 0.1, "Independent TRS interpolation still has a residual gap");
        meta.setTransformationInterpolationDuration(2);
        model.draw();
        assertEquals(2, meta.getTransformationInterpolationDuration(), "Explicit durations remain authoritative");
        model.destroy();
    }

    private static double[] rotatingJointErrors(int duration) {
        double angle = 0, gap = 0, positionError = 0;
        Point translation = new Vec(4, 0, 0);
        for (int tick = 1; tick <= 80; tick++) {
            double targetAngle = tick * 0.5; // 573 degrees/second; shortest slerp stays unambiguous
            Point target = new Vec(4 * Math.cos(targetAngle), 4 * Math.sin(targetAngle), 0);
            // Vanilla snapshots the currently interpolated TRS at every new target. For
            // coplanar rotations shortest quaternion slerp is exactly linear in this angle.
            for (int frame = 0; frame <= 10; frame++) { // 200 FPS, including tick boundaries
                double elapsed = frame / 10.0, fraction = elapsed / duration;
                double renderedAngle = angle + (targetAngle - angle) * fraction;
                Point parentJoint = new Vec(4 * Math.cos(renderedAngle), 4 * Math.sin(renderedAngle), 0);
                Point childJoint = translation.add(target.sub(translation).mul(fraction));
                double authoredAngle = (tick - 1 + elapsed) * 0.5;
                Point authored = new Vec(4 * Math.cos(authoredAngle), 4 * Math.sin(authoredAngle), 0);
                gap = Math.max(gap, parentJoint.distance(childJoint));
                positionError = Math.max(positionError,
                        Math.max(parentJoint.distance(authored), childJoint.distance(authored)));
            }
            angle += (targetAngle - angle) / duration;
            translation = translation.add(target.sub(translation).div(duration));
        }
        return new double[]{gap, positionError};
    }

    @Test void cachedHierarchyPreservesCustomAncestorTransform() {
        var model = new Model();
        var ancestor = new ModelBonePartDisplay(Vec.ZERO, "custom", Vec.ZERO, model, 1) {
            @Override public Point applyTransform(Point p) { return super.applyTransform(p).add(10, -20, 30); }
        };
        var middle = new ModelBonePartDisplay(Vec.ZERO, "middle", Vec.ZERO, model, 1);
        var leaf = new ModelBonePartDisplay(Vec.ZERO, "leaf", Vec.ZERO, model, 1);
        middle.setParent(ancestor); leaf.setParent(middle);
        assertThrows(UnsupportedOperationException.class, () -> ancestor.sampleLocalPose(0, a -> a.weight()),
                "GPU sampling must not silently bypass custom transforms");
        ModelBoneImpl.beginDrawFrame();
        BoneTransformTest.assertPoint(new Vec(11, -18, 33), leaf.applyTransform(new Vec(1, 2, 3)), 1e-9);
        ancestor.destroy(); middle.destroy(); leaf.destroy();
    }

    @Test void negativePitchDoesNotWrapIntoANinetyDegreeSnap() {
        var model = new Model();
        var bone = new ModelBonePartDisplay(Vec.ZERO, "bone", Vec.ZERO, model, 1);
        model.add(bone);
        model.setGlobalRotation(360, -15);
        assertEquals(-15f, bone.getEntity().getPosition().pitch());
        model.destroy();
    }

    @Test void unitQuaternionPointRotationMatchesEulerReference() {
        Point rotation = new Vec(23, -71, 19), point = new Vec(2, -4, 6);
        BoneTransformTest.assertPoint(ModelMath.rotate(point, rotation), new Quaternion(rotation).transform(point), 1e-12);
    }

    private static Quaternion quaternion(float[] q) { return new Quaternion(q[0], q[1], q[2], q[3]); }
}
