package ca.atlasengine.multipart.animations;

import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.ModelLoader;
import ca.atlasengine.multipart.mql.MQLPoint;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class CachedFrameProviderTest {
    @Test void onlyDeterministicStandardProvidersOptIntoPredictionCaching() throws Exception {
        var keys=new LinkedHashMap<Double,BoneAnimationImpl.PointInterpolation>();
        keys.put(0d,new BoneAnimationImpl.PointInterpolation(new MQLPoint(0,0,0),"linear"));
        assertTrue(new CachedFrameProvider(20,keys,ModelLoader.AnimationType.ROTATION).supportsPredictionCache());
        assertTrue(new ComputedFrameProvider(keys,ModelLoader.AnimationType.ROTATION,20).supportsPredictionCache());
        assertFalse(new ComputedFrameProvider(keys,ModelLoader.AnimationType.ROTATION,20){}.supportsPredictionCache());
        assertFalse(new CachedFrameProvider(20,keys,ModelLoader.AnimationType.ROTATION){}.supportsPredictionCache());
        FrameProvider custom=tick->Vec.ZERO;assertFalse(custom.supportsPredictionCache());
        var expression=new MQLPoint(com.google.gson.JsonParser.parseString("{\"x\":\"query.anim_time\",\"y\":0,\"z\":0}").getAsJsonObject());
        keys.put(0d,new BoneAnimationImpl.PointInterpolation(expression,"linear"));
        assertTrue(new CachedFrameProvider(20,keys,ModelLoader.AnimationType.ROTATION).supportsPredictionCache());
        var external=new MQLPoint(com.google.gson.JsonParser.parseString("{\"x\":\"query.head_yaw\",\"y\":0,\"z\":0}").getAsJsonObject());
        keys.put(0d,new BoneAnimationImpl.PointInterpolation(external,"linear"));
        assertFalse(new CachedFrameProvider(20,keys,ModelLoader.AnimationType.ROTATION).supportsPredictionCache());
        assertFalse(new ComputedFrameProvider(keys,ModelLoader.AnimationType.ROTATION,20).supportsPredictionCache());
    }

    @Test
    void animationSecondsAdvanceAtTwentyFramesPerSecond() {
        var keys = new LinkedHashMap<Double, BoneAnimationImpl.PointInterpolation>();
        keys.put(0.0, new BoneAnimationImpl.PointInterpolation(new MQLPoint(0, 0, 0), "linear"));
        keys.put(1.0, new BoneAnimationImpl.PointInterpolation(new MQLPoint(20, 0, 0), "linear"));
        var frames = new CachedFrameProvider(20, keys, ModelLoader.AnimationType.TRANSLATION);

        assertEquals(0, frames.getFrame(0).x(), 1e-9);
        // WSEE mirrors Blockbench X into Minecraft's coordinate convention.
        assertEquals(-2.5, frames.getFrame(10).x(), 1e-9);
        assertEquals(-5, frames.getFrame(20).x(), 1e-9);
        assertNotEquals(frames.getFrame(0), frames.getFrame(10));
    }

    @Test
    void emptyChannelsUseIdentityTransforms() {
        var empty = new LinkedHashMap<Double, BoneAnimationImpl.PointInterpolation>();
        var rotation = new CachedFrameProvider(20, empty,
                ModelLoader.AnimationType.ROTATION).getFrame(10);
        assertEquals(0, rotation.x(), 1e-9);
        assertEquals(0, rotation.y(), 1e-9);
        assertEquals(0, rotation.z(), 1e-9);
        assertEquals(Vec.ONE, new CachedFrameProvider(20, empty,
                ModelLoader.AnimationType.SCALE).getFrame(10));
    }
}
