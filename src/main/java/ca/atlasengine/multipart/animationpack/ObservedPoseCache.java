package ca.atlasengine.multipart.animationpack;

import ca.atlasengine.multipart.model_bones.PoseSnapshot;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * One-tick windows between two received server poses, reused for identical local-pose pairs of one
 * rig. Such a window is a straight line whose only error is rounding, so it is not validated:
 * measuring it cost a crowd whose models all wait for their first curve most of a second.
 */
final class ObservedPoseCache {
    private record Key(Object from,Object to) {}
    private final List<RuntimePoseWindow.Bone> bones;
    private final LinkedHashMap<Key,RuntimePoseWindow> entries=new LinkedHashMap<>(16,.75f,true);
    ObservedPoseCache(List<RuntimePoseWindow.Bone> bones){this.bones=List.copyOf(bones);}
    void clear(){entries.clear();}
    RuntimePoseWindow window(PoseSnapshot from,PoseSnapshot to) {
        var key=new Key(from.localCacheKey(),to.localCacheKey());var window=entries.get(key);
        if(window==null) {
            window=RuntimePoseWindow.between(bones,0,from,to.withRoot(from.root()));
            entries.put(key,window);while(entries.size()>32)entries.pollFirstEntry();
        }
        return window.withRoot(from.root());
    }
}
