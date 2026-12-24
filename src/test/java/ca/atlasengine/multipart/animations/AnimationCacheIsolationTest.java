package ca.atlasengine.multipart.animations;

import com.google.gson.JsonParser;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.ModelLoader;
import ca.atlasengine.multipart.model_bones.ModelBone;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class AnimationCacheIsolationTest {
    private static ModelBone bone() {
        return (ModelBone)Proxy.newProxyInstance(ModelBone.class.getClassLoader(),new Class[]{ModelBone.class},
                (_,method,_) -> method.getName().equals("getName")?"arm":null);
    }
    @Test void differentDefinitionsAndLengthsCannotBorrowTheSameNamedChannels() {
        String model=UUID.randomUUID().toString();
        var source=JsonParser.parseString("{\"0\":[0,0,0],\"1\":[16,0,0]}");
        var first=new BoneAnimationImpl(model,"move","arm",bone(),source,ModelLoader.AnimationType.TRANSLATION,1,true);
        var changed=new BoneAnimationImpl(model,"move","arm",bone(),JsonParser.parseString("{\"0\":[32,0,0],\"1\":[32,0,0]}"),ModelLoader.AnimationType.TRANSLATION,1,true);
        assertEquals(new Vec(-8,0,0),changed.getTransformAtTime(0));
        assertEquals(0,first.getTransformAtTime(0).length(),1e-12);
        var longer=new BoneAnimationImpl(model,"move","arm",bone(),source,ModelLoader.AnimationType.TRANSLATION,2,true);
        assertEquals(new Vec(-4,0,0),longer.getTransformAtTime(30),"Length is part of frame-provider identity");
        source.getAsJsonObject().add("0",JsonParser.parseString("[200,0,0]"));
        assertEquals(0,first.getTransformAtTime(0).length(),1e-12,"Caller mutation cannot change an already registered definition");
    }
    @Test void contentSharingSeparatesTypesAndOwnsItsSourceSnapshot() {
        ModelLoader.clearCache();
        var source=JsonParser.parseString("{\"0\":[1,2,3]}");
        var original=ModelLoader.cachedFrames(ModelLoader.AnimationType.ROTATION,20,false,source,
                snapshot -> { snapshot.getAsJsonObject().addProperty("mutation",true); return tick -> Vec.ONE; });
        var same=ModelLoader.cachedFrames(ModelLoader.AnimationType.ROTATION,20,false,source,
                _ -> {throw new AssertionError("Identical content should compile once");});
        assertSame(original,same);
        assertFalse(source.getAsJsonObject().has("mutation"));
        var scale=ModelLoader.cachedFrames(ModelLoader.AnimationType.SCALE,20,false,source,_ -> tick -> Vec.ZERO);
        assertNotSame(original,scale);
        source.getAsJsonObject().addProperty("changed",true);
        var changed=ModelLoader.cachedFrames(ModelLoader.AnimationType.ROTATION,20,false,source,_ -> tick -> Vec.ZERO);
        assertNotSame(original,changed);
    }

    @Test void evictionBoundsRetainedChannelsAndFramesWithoutInvalidatingLiveProviders() {
        ModelLoader.clearCache();
        var source=JsonParser.parseString("{}");
        FrameProvider retained=ModelLoader.cachedFrames(ModelLoader.AnimationType.ROTATION,1,false,source,_ -> tick -> Vec.ONE);
        for(int i=0;i<=ModelLoader.frameCacheCurveLimit();i++) {
            var key=JsonParser.parseString("{\"id\":"+i+"}");
            ModelLoader.cachedFrames(ModelLoader.AnimationType.ROTATION,1,false,key,_ -> tick -> Vec.ZERO);
        }
        var replacement=ModelLoader.cachedFrames(ModelLoader.AnimationType.ROTATION,1,false,source,_ -> tick -> Vec.ZERO);
        assertNotSame(retained,replacement);
        assertEquals(Vec.ONE,retained.getFrame(0));
        ModelLoader.clearCache();
        for(int i=0;i<=ModelLoader.frameCacheFrameLimit()/32768;i++) {
            var key=JsonParser.parseString("{\"id\":"+i+"}");
            ModelLoader.cachedFrames(ModelLoader.AnimationType.ROTATION,32767,false,key,_ -> tick -> Vec.ONE);
        }
        var first=ModelLoader.cachedFrames(ModelLoader.AnimationType.ROTATION,32767,false,
                JsonParser.parseString("{\"id\":0}"),_ -> tick -> Vec.ZERO);
        assertEquals(Vec.ZERO,first.getFrame(0),"Frame budget must evict even below channel-count limit");
    }

    @Test void clearDuringCompilationDoesNotRepopulateAnObsoleteGeneration() {
        ModelLoader.clearCache();
        var source=JsonParser.parseString("{}");
        var first=ModelLoader.cachedFrames(ModelLoader.AnimationType.ROTATION,20,false,source,
                _ -> { ModelLoader.clearCache(); return tick -> Vec.ONE; });
        var next=ModelLoader.cachedFrames(ModelLoader.AnimationType.ROTATION,20,false,source,_ -> tick -> Vec.ZERO);
        assertNotSame(first,next);
    }
}
