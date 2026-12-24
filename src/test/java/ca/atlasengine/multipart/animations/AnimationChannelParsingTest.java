package ca.atlasengine.multipart.animations;

import com.google.gson.JsonParser;
import ca.atlasengine.multipart.ModelLoader;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AnimationChannelParsingTest {
    static java.util.LinkedHashMap<Double,BoneAnimationImpl.PointInterpolation> parse(String json) {
        return BoneAnimationImpl.parseChannel(JsonParser.parseString(json));
    }
    @Test void directVectorsAndXyzObjectsParseAtZeroAndEvaluateRealMolang() {
        for(String json:new String[]{"[2,\"query.anim_time*20\",4]","{\"x\":2,\"y\":\"query.anim_time*20\",\"z\":4}"}) {
            var channel=parse(json);assertEquals(java.util.List.of(0d),java.util.List.copyOf(channel.keySet()));
            var point=channel.get(0d).p().evaluate(.5);assertEquals(2,point.x());assertEquals(10,point.y());assertEquals(4,point.z());
            assertEquals("linear",channel.get(0d).lerp());assertSame(channel.get(0d).p(),channel.get(0d).post());
        }
    }
    @Test void unsortedNumericVectorsAndXyzMapsInterpolateWithDefaultLinearMode() {
        var channel=parse("{\"1\":{\"x\":8,\"y\":0,\"z\":0},\"0\":[0,0,0]}");
        assertEquals(java.util.List.of(0d,1d),java.util.List.copyOf(channel.keySet()));
        assertEquals(-1,new CachedFrameProvider(20,channel,ModelLoader.AnimationType.TRANSLATION).getFrame(10).x(),1e-12);
    }
    @Test void convertedAndStandardPrePostPreserveDiscontinuousLeftAndRightValues() {
        for(String middle:new String[]{"{\"post\":[{\"x\":10,\"y\":0,\"z\":0},{\"x\":30,\"y\":0,\"z\":0}]}",
                "{\"pre\":[10,0,0],\"post\":[30,0,0]}"}) {
            var channel=parse("{\"0\":[0,0,0],\"1\":"+middle+",\"2\":[40,0,0]}");
            assertEquals(9.99,Interpolator.interpolateTranslation(.999,channel,2).x(),1e-9);
            assertEquals(30,Interpolator.interpolateTranslation(1,channel,2).x(),1e-12);
            assertEquals(35,Interpolator.interpolateTranslation(1.5,channel,2).x(),1e-12);
            assertNotSame(channel.get(1d).p(),channel.get(1d).post());
        }
    }
    @Test void actualHandlerAttachesDirectProceduralVectorChannelsAndChangesThePose() {
        var model=new AnimationReplacementTest.Model();var handler=new AnimationReplacementTest.Handler(model);
        try {
            handler.registerAnimation("math",JsonParser.parseString("""
                    {"loop":true,"animation_length":0,"bones":{"arm":{"rotation":[0,"query.anim_time*20",0]}}}
                    """),0);handler.playRepeat("math");
            assertEquals(1,model.arm.channelCount());assertEquals(java.util.Set.of("arm"),handler.getAnimation("math").getAnimatedBones());
            for(int i=0;i<4;i++)handler.getAnimation("math").tick();
            assertEquals(-4,model.arm.sampleLocalPose(0,BoneAnimation::weight).rotation().y(),1e-9);
        } finally {handler.destroy();model.destroy();}
    }
    @Test void malformedVectorsTimesAndWrappersAreRejectedRatherThanBecomingEmptyChannels() {
        for(String json:new String[]{"[1,2]","[1,true,3]","{\"x\":[]}","{\"NaN\":[1,2,3]}","{\"-1\":[1,2,3]}",
                "{\"0\":[1,2,3],\"0.0\":[4,5,6]}","{\"0\":{\"post\":[]}}","{\"0\":{\"post\":[[1,2,3],[4,5,6],[7,8,9]]}}",
                "{\"0\":{\"post\":[1,2,3],\"lerp_mode\":false}}"})
            assertThrows(IllegalArgumentException.class,()->parse(json),json);
    }
    @Test void malformedDirectReplacementPreservesAttachedChannelsAndPlayback() {
        var model=new AnimationReplacementTest.Model();var handler=new AnimationReplacementTest.Handler(model);
        try {
            handler.registerAnimation("move",AnimationReplacementTest.clip(16),0);handler.playRepeat("move");var original=handler.getAnimation("move");
            long revision=model.posePredictionRevision();
            var invalid=AnimationReplacementTest.clip(32).getAsJsonObject();invalid.getAsJsonObject("bones").getAsJsonObject("arm").add("rotation",JsonParser.parseString("[1,2]"));
            assertThrows(IllegalArgumentException.class,()->handler.registerAnimation("move",invalid,0));
            assertSame(original,handler.getAnimation("move"));assertEquals(revision,model.posePredictionRevision());assertEquals(1,model.arm.channelCount());
            assertEquals(-4,model.arm.applyTransform(net.minestom.server.coordinate.Vec.ZERO).x(),1e-12);
        } finally {handler.destroy();model.destroy();}
    }
}
