package ca.atlasengine.multipart.animations;

import com.google.gson.JsonParser;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.ModelLoader;
import ca.atlasengine.multipart.model_bones.ModelBone;
import ca.atlasengine.multipart.mql.MQLPoint;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AnimationPredictionTest {
    private BoneAnimationImpl channel(boolean loop) { return channel(loop,"arm"); }

    private BoneAnimationImpl channel(boolean loop,String name) {
        var bone = (ModelBone) Proxy.newProxyInstance(ModelBone.class.getClassLoader(),
                new Class<?>[]{ModelBone.class}, (_, method, _) ->
                        method.getName().equals("getName") ? name : null);
        return new BoneAnimationImpl(UUID.randomUUID().toString(), "move", name, bone,
                JsonParser.parseString("{\"0\":[0,0,0],\"1\":[20,0,0]}"),
                ModelLoader.AnimationType.TRANSLATION, 1, loop);
    }

    @Test void restoringAMaskDuringReversePlaybackRestoresTheOwnerDirection() {
        var arm=channel(true,"arm");var hand=channel(true,"hand");
        var animation=new ModelAnimationClassic("move",20,0,new HashSet<>(java.util.Set.of(arm,hand)),
                new HashSet<>(java.util.Set.of("arm","hand")),true);
        animation.setDirection(AnimationHandler.AnimationDirection.BACKWARD);animation.play(false);
        animation.tick();animation.stop(java.util.Set.of("hand"));animation.tick();animation.play(true);
        assertEquals(arm.getTransform(),hand.getTransform());
        animation.tick();
        assertEquals(arm.getTransform(),hand.getTransform(),"Resumed masked channel must not silently run forward");
    }

    @Test void fullyStoppedReverseClipResumesInItsOwnersDirection() {
        var arm=channel(true,"arm");
        var animation=new ModelAnimationClassic("move",20,0,new HashSet<>(java.util.Set.of(arm)),
                new HashSet<>(java.util.Set.of("arm")),true);
        animation.setDirection(AnimationHandler.AnimationDirection.BACKWARD);animation.play(false);
        animation.stop();animation.play(true);
        assertEquals(19,arm.getTick());
        animation.tick();assertEquals(18,arm.getTick());
    }

    @Test void predictionsMatchAdvancementWithoutMutatingPlaybackAcrossEndpoints() {
        for (boolean loop : new boolean[]{false,true}) {
            for (var direction : AnimationHandler.AnimationDirection.values()) {
                for (short start : new short[]{0,1,19,20}) {
                    var predicted = channel(loop);
                    var advanced = channel(loop);
                    predicted.setDirection(direction); advanced.setDirection(direction);
                    predicted.resume(start); advanced.resume(start);
                    for (int ahead = 0; ahead < 65; ahead++) {
                        assertEquals(advanced.getTransform(), predicted.sampleTransform(ahead),
                                loop + " " + direction + " " + start + " +" + ahead);
                        assertEquals(start, predicted.getTick());
                        assertTrue(predicted.isPlaying());
                        advanced.tick();
                    }
                }
            }
        }
    }

    /** A procedural clock goes back after 27 minutes, where its motion goes on, and predictions follow. */
    @Test void proceduralPredictionsFollowTheClockWrap() {
        for (var direction : new AnimationHandler.AnimationDirection[]{
                AnimationHandler.AnimationDirection.FORWARD, AnimationHandler.AnimationDirection.BACKWARD}) {
            boolean reverse = direction == AnimationHandler.AnimationDirection.BACKWARD;
            var predicted = procedural(); var advanced = procedural();
            predicted.setDirection(direction); advanced.setDirection(direction);
            short start = (short) (reverse ? Short.MIN_VALUE + 8 : Short.MAX_VALUE - 7);
            predicted.resume(start); advanced.resume(start);
            // The value the wrapped clock produces first appears nine/eight ticks from here.
            assertEquals(reverse ? 9 : 8, predicted.nextSampleBoundary(0), 1e-9);
            assertEquals(reverse ? 9 : 8, predicted.nextSampleBoundary(3.5), 1e-9);
            for (int ahead = 0; ahead < 40; ahead++) {
                var before = advanced.getTransform();
                assertEquals(before, predicted.sampleTransform(ahead), direction + " +" + ahead);
                advanced.tick();
                // 90 degrees per second with an amplitude of 10: at most 0.79 in a tick.
                assertTrue(before.distance(advanced.getTransform()) < .8, direction + " jumps at +" + ahead);
            }
            assertTrue(Math.abs(advanced.getTick()) < 5000, "The clock went back");
        }
    }
    private BoneAnimationImpl procedural() {
        var bone = (ModelBone) Proxy.newProxyInstance(ModelBone.class.getClassLoader(),
                new Class<?>[]{ModelBone.class}, (_, method, _) ->
                        method.getName().equals("getName") ? "arm" : null);
        return new BoneAnimationImpl(UUID.randomUUID().toString(), "sway", "arm", bone,
                JsonParser.parseString("[\"math.sin(q.anim_time*90)*10\",0,0]"),
                ModelLoader.AnimationType.TRANSLATION, 0, true);
    }

    @Test void reverseGlidesFromTheFirstEndpointIntoItsRestart() {
        var channel = channel(true);
        channel.setDirection(AnimationHandler.AnimationDirection.BACKWARD);
        channel.resume((short)0);
        assertEquals(-2.375, channel.sampleTransform(.5).x(), 1e-12);
        assertEquals(-4.75, channel.sampleTransform(1).x(), 1e-12);
        assertEquals(-4.625, channel.sampleTransform(1.5).x(), 1e-12);
        channel.stop();
        assertEquals(Vec.ZERO, channel.sampleTransform(12.5));
    }

    @Test void fractionalSamplingUsesAuthoredSplineNotCachedTickLerp() {
        var keys = new LinkedHashMap<Double, BoneAnimationImpl.PointInterpolation>();
        keys.put(0.0,new BoneAnimationImpl.PointInterpolation(new MQLPoint(0,0,0),"catmullrom"));
        keys.put(.05,new BoneAnimationImpl.PointInterpolation(new MQLPoint(10,0,0),"catmullrom"));
        keys.put(.1,new BoneAnimationImpl.PointInterpolation(new MQLPoint(-20,0,0),"catmullrom"));
        var frames = new CachedFrameProvider(2,keys,ModelLoader.AnimationType.TRANSLATION);
        assertEquals(-1.71875,frames.getFrame(.5).x(),1e-12);
        assertNotEquals((frames.getFrame(0).x()+frames.getFrame(1).x())/2,frames.getFrame(.5).x());
        keys.clear();
        assertEquals(-1.71875,frames.getFrame(.5).x(),1e-12,"provider owns its keyframe map");
        assertThrows(IllegalArgumentException.class,()->frames.getFrame(Double.NaN));
        FrameProvider custom = tick -> Vec.ZERO;
        assertEquals(Vec.ZERO,custom.getFrame(2.0));
        assertThrows(UnsupportedOperationException.class,()->custom.getFrame(.5));
    }

    @Test void predictedBlendClampsAtTargetAndDoesNotAdvanceChannels() {
        var bone = channel(true);
        var model = new ModelAnimationClassic("move",20,0,new HashSet<>(java.util.Set.of(bone)),
                new HashSet<>(java.util.Set.of("arm")),true);
        model.setWeight(.2); model.blendTo(.8,3);
        assertEquals(.3,model.sampleWeight(.5),1e-12);
        assertEquals(3,model.nextWeightBoundary(0),1e-12);
        assertEquals(Double.POSITIVE_INFINITY,model.nextWeightBoundary(3));
        assertEquals(.8,model.sampleWeight(100),1e-12);
        assertEquals(.2,bone.weight(),1e-12);
        model.tick();
        assertEquals(.4,model.weight(),1e-12);
        model.blendTo(.1,2);
        assertEquals(.25,model.sampleWeight(1),1e-12);
        assertEquals(2,model.nextWeightBoundary(1),1e-12);
        assertEquals(Double.POSITIVE_INFINITY,model.nextWeightBoundary(2));
        assertEquals(.1,model.sampleWeight(3),1e-12);
    }

    @Test void proceduralTimeIsEvaluatedAtFractionalTicks() throws Exception {
        var keys = new LinkedHashMap<Double, BoneAnimationImpl.PointInterpolation>();
        var point = new MQLPoint(JsonParser.parseString("[\"query.anim_time * 20\",0,0]").getAsJsonArray());
        keys.put(0.0,new BoneAnimationImpl.PointInterpolation(point,"linear"));
        var frames = new ComputedFrameProvider(keys,ModelLoader.AnimationType.TRANSLATION,0);
        assertEquals(-.625,frames.getFrame(2.5).x(),1e-12);
        assertEquals(-.5,frames.getFrame(2).x(),1e-12);
        assertThrows(IllegalArgumentException.class,()->frames.getFrame(Double.POSITIVE_INFINITY));
        var cached=new CachedFrameProvider(20,keys,ModelLoader.AnimationType.TRANSLATION);
        assertEquals(-.625,cached.getFrame(2.5).x(),1e-12);
        assertFalse(point.isConstant());
        assertTrue(new MQLPoint(1,2,3).isConstant());
        assertEquals(Double.POSITIVE_INFINITY,cached.nextFrameBoundary(0,false),"A smooth time expression has no corner after its only keyframe");
        assertEquals(Double.NEGATIVE_INFINITY,frames.nextFrameBoundary(2.5,true));
        assertTrue(cached.supportsPredictionCache(),"Deterministic finite phases may reuse validated windows");
    }

    @Test void boundariesSeparateEndpointHoldsAndLoopResetsInBothDirections() {
        var channel=channel(true); channel.play();
        // Twenty ticks a round; the last one moves over to the first frame.
        assertEquals(19,channel.nextSampleBoundary(0));
        assertEquals(20,channel.nextSampleBoundary(19));
        assertEquals(39,channel.nextSampleBoundary(20));
        channel.setDirection(AnimationHandler.AnimationDirection.BACKWARD); channel.resume((short)1);
        assertEquals(1,channel.nextSampleBoundary(0));
        assertEquals(2,channel.nextSampleBoundary(1));
        assertEquals(21,channel.nextSampleBoundary(2));
        channel.setDirection(AnimationHandler.AnimationDirection.PAUSE);
        assertEquals(Double.POSITIVE_INFINITY,channel.nextSampleBoundary(0));
        var nonloop=channel(false);nonloop.play();
        assertEquals(20,nonloop.nextSampleBoundary(0));
        assertEquals(Double.POSITIVE_INFINITY,nonloop.nextSampleBoundary(20));
    }

    /** A loop that ends where it began neither pauses nor jumps at its restart, in either direction. */
    @Test void aLoopKeepsMovingThroughItsRestart() {
        var bone = (ModelBone) Proxy.newProxyInstance(ModelBone.class.getClassLoader(),
                new Class<?>[]{ModelBone.class}, (_, method, _) -> method.getName().equals("getName") ? "wheel" : null);
        // One turn every ten ticks.
        var wheel = new BoneAnimationImpl(UUID.randomUUID().toString(), "roll", "wheel", bone,
                JsonParser.parseString("{\"0\":[0,0,0],\"0.5\":[0,0,360]}"), ModelLoader.AnimationType.ROTATION, .5, true);
        for (var direction : new AnimationHandler.AnimationDirection[]{
                AnimationHandler.AnimationDirection.FORWARD, AnimationHandler.AnimationDirection.BACKWARD}) {
            wheel.setDirection(direction);
            wheel.resume((short) 0);
            for (double at = 0; at < 30; at += .25) {
                double turned = Math.IEEEremainder(wheel.sampleTransform(at + .25).z() - wheel.sampleTransform(at).z(), 360);
                assertEquals(direction == AnimationHandler.AnimationDirection.FORWARD ? 9 : -9, turned, 1e-6, direction + " at tick " + at);
            }
        }
    }
}
