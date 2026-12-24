package ca.atlasengine.multipart.model_bones;

import ca.atlasengine.multipart.animations.BoneAnimation;

import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/** What the pose of one bone is predicted from: the bone itself, or a copy of it at one moment. */
@org.jetbrains.annotations.ApiStatus.Internal
public interface PoseSource {
    ModelBoneImpl.LocalPose sampleLocalPose(double ticksAhead, ToDoubleFunction<BoneAnimation> weights);
    /** @param heard which channels count: one that has no weight from then on does not shape the pose */
    double nextLocalPoseBoundary(double ticksAhead, Predicate<BoneAnimation> heard);
    List<Object> predictionCacheKey(double ahead, ToDoubleFunction<BoneAnimation> weights, Predicate<BoneAnimation> heard);
    int exactExpressionChannels();
}
