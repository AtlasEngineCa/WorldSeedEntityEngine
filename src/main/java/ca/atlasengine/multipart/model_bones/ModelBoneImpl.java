package ca.atlasengine.multipart.model_bones;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.instance.Instance;
import net.minestom.server.item.ItemStack;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.ModelLoader.AnimationType;
import ca.atlasengine.multipart.ModelMath;
import ca.atlasengine.multipart.Quaternion;
import ca.atlasengine.multipart.animations.BoneAnimation;
import ca.atlasengine.multipart.model_bones.display_entity.ModelBoneHeadDisplay;
import ca.atlasengine.multipart.mql.ShaderExpression;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

@org.jetbrains.annotations.ApiStatus.Internal
public abstract class ModelBoneImpl implements ModelBone, PoseSource {
    protected final Map<String, ItemStack> items;
    protected final Point pivot;
    protected final String name;
    protected final List<BoneAnimation> allAnimations = new ArrayList<>();
    protected final ArrayList<ModelBone> children = new ArrayList<>();
    protected final GenericModel model;
    protected Point diff;
    private Point cachedLocalPivotDiff;
    private Point cachedLocalPivot;
    protected float scale;
    protected Point offset;
    protected Point rotation;
    protected BoneEntity stand;
    private ModelBone parent;

    // Per-draw memoization of the propagated (local) rotation/scale. These are pure functions of the
    // current animation tick, but were recomputed once per descendant while walking parent chains
    // (O(N*depth) per tick). A thread-local frame token combined with a global invalidation sequence
    // keeps unrelated instance threads isolated while ensuring cross-thread invalidations take effect.
    private static final ThreadLocal<Object> drawFrame = ThreadLocal.withInitial(Object::new);
    private static final AtomicLong globalInvalidation = new AtomicLong();
    public static void beginDrawFrame() {
        drawFrame.set(new Object());
        globalInvalidation.incrementAndGet();
    }
    private Object propFrame;
    private long propRevision = -1;
    private Point cachedPropagatedRotation;
    protected Point proceduralRotation = Vec.ZERO;
    private Point proceduralTranslation = Vec.ZERO, proceduralScale = Vec.ONE;
    public void setProceduralTransform(Point rotation, Point translation, Point scale) {
        Objects.requireNonNull(rotation);
        Objects.requireNonNull(translation);
        Objects.requireNonNull(scale);
        if (proceduralRotation.equals(rotation) && proceduralTranslation.equals(translation) && proceduralScale.equals(scale)) return;
        proceduralRotation=rotation;
        proceduralTranslation=translation;
        proceduralScale=scale;
        invalidateProceduralPose();
    }
    protected void invalidateProceduralPose() {
        if(model instanceof GenericModelImpl standard)standard.invalidateProceduralPose();
        else beginDrawFrame();
    }

    public void invalidatePosePrediction() {
        if (model instanceof GenericModelImpl standard) standard.invalidatePosePrediction();
        else beginDrawFrame();
    }

    /** Local transform in engine coordinates (translation/pivot in quarter source units, rotation in degrees). */
    public record LocalPose(Point translation, Point rotation, Point scale, Point pivot) {}

    public GenericModel ownerModel() {
        return model;
    }

    /** A bone's pose without animation and its playing channels, neither of which change any more. */
    private record FrozenPose(LocalPose rest,List<BoneAnimation> channels) implements PoseSource {
        @Override public LocalPose sampleLocalPose(double ticksAhead,ToDoubleFunction<BoneAnimation> weights){return animated(rest,channels,ticksAhead,weights);}
        @Override public double nextLocalPoseBoundary(double ticksAhead,Predicate<BoneAnimation> heard){return nextBoundary(channels,ticksAhead,heard);}
        @Override public List<Object> predictionCacheKey(double ahead,ToDoubleFunction<BoneAnimation> weights,Predicate<BoneAnimation> heard){return cacheKey(channels,ahead,weights,heard);}
        @Override public int exactExpressionChannels(){return exactChannels(channels);}
    }
    /**
     * This bone as it is now, for reading on another thread.
     * @param freeze copies a channel, see {@link BoneAnimation#frozen}; null when it cannot
     * @return null when a channel cannot be copied
     */
    public PoseSource frozenPose(java.util.function.UnaryOperator<BoneAnimation> freeze) {
        var channels=new ArrayList<BoneAnimation>();
        for(var channel:allAnimations)if(channel!=null && channel.isPlaying()) {
            var copy=freeze.apply(channel);if(copy==null)return null;
            channels.add(copy);
        }
        return new FrozenPose(restPose(),List.copyOf(channels));
    }

    /** Compile independent affine expression contributions; unsupported combinations keep
     * their sampled channels. Uses the same local order as sampleLocalPose. */
    public ShaderExpression[] shaderLocalPose() {
        return shaderLocalPose(0);
    }
    /**
     * {@link #shaderLocalPose()} as it will be {@code ticksAhead} ticks from now, with weights and
     * procedural inputs as they are now; a caller validates the result against sampled poses.
     */
    public ShaderExpression[] shaderLocalPose(double ticksAhead) {
        if(!STANDARD_LOCAL_POSE.get(getClass()))return null;
        for (var channel : allAnimations) {
            if (channel != null && channel.isPlaying() && channel.isLayer() && !channel.isAdditive()) {
                return null; // Override layers compose via lerp and sample cleanly through sampleLocalPose.
            }
        }
        Point r=rotation.add(proceduralRotation);
        if(this instanceof ModelBoneHeadDisplay h)r=r.add(0,h.getHeadRotation(),0);
        double[] base={proceduralTranslation.x(),proceduralTranslation.y(),proceduralTranslation.z(),r.x(),r.y(),r.z(),proceduralScale.x(),proceduralScale.y(),proceduralScale.z()};
        var result=new ShaderExpression[9];
        for(int i=0;i<9;i++)result[i]=ShaderExpression.constant(base[i]);
        for(var channel:allAnimations)if(channel!=null && channel.isPlaying()) {
            int offset=channelOffset(channel.getType());
            var expressions=channel.shaderExpressions(ticksAhead);
            for(int axis=0;axis<3;axis++) {
                int i=offset+axis;
                if(expressions==null || expressions[axis]==null || result[i]==null){result[i]=null;continue;}
                var e=expressions[axis];double weight=channel.weight();
                result[i]=offset==6?result[i].multiply(e.add(ShaderExpression.constant(-1)).multiply(weight)
                        .add(ShaderExpression.constant(1))):result[i].add(e.multiply(weight));
            }
        }
        return result;
    }

    public int exactExpressionChannels() {return exactChannels(allAnimations);}
    private static int exactChannels(List<BoneAnimation> channels) {
        int mask=0;
        for(var channel:channels)if(channel!=null && channel.isPlaying() && channel.requiresExactExpression())
            mask|=7<<channelOffset(channel.getType());
        return mask;
    }

    /** First index of a channel type's three axes in the translation/rotation/scale layout. */
    private static int channelOffset(AnimationType type) {
        return switch(type){case TRANSLATION->0;case ROTATION->3;case SCALE->6;};
    }

    /** Null means some custom channel cannot safely share future windows. */
    public List<Object> predictionCacheKey(double ahead,ToDoubleFunction<BoneAnimation> weights) {return cacheKey(allAnimations,ahead,weights,_->true);}
    @Override public List<Object> predictionCacheKey(double ahead,ToDoubleFunction<BoneAnimation> weights,Predicate<BoneAnimation> heard) {return cacheKey(allAnimations,ahead,weights,heard);}
    private static List<Object> cacheKey(List<BoneAnimation> channels,double ahead,ToDoubleFunction<BoneAnimation> weights,Predicate<BoneAnimation> heard) {
        var keys=new ArrayList<Object>();
        for(var channel:channels)if(channel!=null&&channel.isPlaying()&&heard.test(channel)) {
            Object key=channel.predictionCacheKey(ahead);if(key==null)return null;
            keys.add(key);keys.add(weights.applyAsDouble(channel));
        }
        return List.copyOf(keys);
    }

    /** Earliest channel boundary; the caller must also consider blend endpoints and API changes. */
    public double nextLocalPoseBoundary(double ticksAhead) {return nextBoundary(allAnimations,ticksAhead,_->true);}
    @Override public double nextLocalPoseBoundary(double ticksAhead,Predicate<BoneAnimation> heard) {return nextBoundary(allAnimations,ticksAhead,heard);}
    private static double nextBoundary(List<BoneAnimation> channels,double ticksAhead,Predicate<BoneAnimation> heard) {
        if (!Double.isFinite(ticksAhead) || ticksAhead < 0)
            throw new IllegalArgumentException("Prediction must use a finite nonnegative tick offset");
        double next = Double.POSITIVE_INFINITY;
        for (BoneAnimation animation : channels)
            if (animation != null && animation.isPlaying() && heard.test(animation))
                next = Math.min(next, animation.nextSampleBoundary(ticksAhead));
        return next;
    }

    /**
     * Read-only pose prediction. The caller supplies each channel's future blend weight and must
     * invalidate prepared windows when playback, masks, or procedural values change. Procedural
     * and head overrides are held at their current values; this does not predict external inputs.
     */
    public LocalPose sampleLocalPose(double ticksAhead,
                                    ToDoubleFunction<BoneAnimation> weights) {
        if (!Double.isFinite(ticksAhead) || ticksAhead < 0)
            throw new IllegalArgumentException("Prediction must use a finite nonnegative tick offset");
        if (!STANDARD_LOCAL_POSE.get(getClass()))
            throw new UnsupportedOperationException("Custom bone transforms require a local-pose sampler");
        return animated(restPose(),allAnimations,ticksAhead,weights);
    }

    private static LocalPose animated(LocalPose rest,List<BoneAnimation> channels,double ticksAhead,ToDoubleFunction<BoneAnimation> weights) {
        Point animTrans = Vec.ZERO;
        Point animRot = Vec.ZERO;
        Point animScale = Vec.ONE;
        boolean hasLayers = false;

        for (int i = 0, n = channels.size(); i < n; i++) {
            BoneAnimation animation = channels.get(i);
            if (animation == null || !animation.isPlaying()) continue;
            if (animation.isLayer()) {
                hasLayers = true;
                continue;
            }
            double weight = weights.applyAsDouble(animation);
            if (weight == 0) continue;
            Point value = animation.sampleTransform(ticksAhead);
            switch (animation.getType()) {
                case TRANSLATION -> {
                    if (!value.isZero()) {
                        animTrans = weight == 1.0 ? animTrans.add(value) : animTrans.add(value.mul(weight));
                    }
                }
                case ROTATION -> {
                    if (!value.isZero()) {
                        animRot = weight == 1.0 ? animRot.add(value) : animRot.add(value.mul(weight));
                    }
                }
                case SCALE -> {
                    if (value.x() != 1.0 || value.y() != 1.0 || value.z() != 1.0) {
                        if (weight == 1.0) {
                            animScale = animScale.mul(value);
                        } else {
                            animScale = animScale.mul(
                                    1.0 + (value.x() - 1.0) * weight,
                                    1.0 + (value.y() - 1.0) * weight,
                                    1.0 + (value.z() - 1.0) * weight);
                        }
                    }
                }
            }
        }

        if (hasLayers) {
            List<BoneAnimation> overrideLayers = new ArrayList<>();
            List<BoneAnimation> additiveLayers = new ArrayList<>();
            for (int i = 0, n = channels.size(); i < n; i++) {
                BoneAnimation animation = channels.get(i);
                if (animation == null || !animation.isPlaying() || !animation.isLayer()) continue;
                if (animation.isAdditive()) additiveLayers.add(animation);
                else overrideLayers.add(animation);
            }
            if (overrideLayers.size() > 1) {
                overrideLayers.sort(java.util.Comparator.comparingInt(BoneAnimation::layerPriority));
            }
            for (BoneAnimation animation : overrideLayers) {
                double w = Math.clamp(weights.applyAsDouble(animation), 0.0, 1.0);
                if (w == 0) continue;
                Point value = animation.sampleTransform(ticksAhead);
                switch (animation.getType()) {
                    case TRANSLATION -> animTrans = w == 1.0 ? value : lerpPoint(animTrans, value, w);
                    case ROTATION -> animRot = w == 1.0 ? value : lerpPoint(animRot, value, w);
                    case SCALE -> animScale = w == 1.0 ? value : lerpPoint(animScale, value, w);
                }
            }
            for (BoneAnimation animation : additiveLayers) {
                double w = weights.applyAsDouble(animation);
                if (w == 0) continue;
                Point value = animation.sampleTransform(ticksAhead);
                switch (animation.getType()) {
                    case TRANSLATION -> {
                        if (!value.isZero()) animTrans = w == 1.0 ? animTrans.add(value) : animTrans.add(value.mul(w));
                    }
                    case ROTATION -> {
                        if (!value.isZero()) animRot = w == 1.0 ? animRot.add(value) : animRot.add(value.mul(w));
                    }
                    case SCALE -> {
                        if (value.x() != 1.0 || value.y() != 1.0 || value.z() != 1.0) {
                            animScale = w == 1.0 ? animScale.mul(value) : animScale.mul(
                                    1.0 + (value.x() - 1.0) * w,
                                    1.0 + (value.y() - 1.0) * w,
                                    1.0 + (value.z() - 1.0) * w);
                        }
                    }
                }
            }
        }

        return new LocalPose(animTrans.isZero() ? rest.translation() : rest.translation().add(animTrans),
                animRot.isZero() ? rest.rotation() : rest.rotation().add(animRot), animScale.mul(rest.scale()), rest.pivot());
    }

    /** The local pose while no animation plays. */
    private LocalPose restPose() {
        Point rotation = proceduralRotation.isZero() ? this.rotation : this.rotation.add(proceduralRotation);
        if (this instanceof ModelBoneHeadDisplay head) {
            double headRot = head.getHeadRotation();
            if (headRot != 0) rotation = rotation.add(0, headRot, 0);
        }

        Point localPivot = cachedLocalPivot;
        if (localPivot == null || cachedLocalPivotDiff != diff) {
            localPivot = diff == null ? pivot : pivot.sub(diff);
            cachedLocalPivot = localPivot;
            cachedLocalPivotDiff = diff;
        }
        return new LocalPose(proceduralTranslation, rotation, proceduralScale, localPivot);
    }

    private static Point lerpPoint(Point a, Point b, double t) {
        return new Vec(
                a.x() + (b.x() - a.x()) * t,
                a.y() + (b.y() - a.y()) * t,
                a.z() + (b.z() - a.z()) * t
        );
    }

    private static final ClassValue<Boolean> STANDARD_LOCAL_POSE = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                Class<?> rotationOwner = type.getMethod("getPropagatedRotation").getDeclaringClass();
                return type.getMethod("applyTransform", Point.class).getDeclaringClass() == ModelBoneImpl.class
                        && type.getMethod("getPropagatedScale").getDeclaringClass() == ModelBoneImpl.class
                        && (rotationOwner == ModelBoneImpl.class || rotationOwner == ModelBoneHeadDisplay.class);
            } catch (NoSuchMethodException impossible) { throw new AssertionError(impossible); }
        }
    };

    private Point cachedPropagatedScale;
    // per-draw memoized WORLD rotation/scale so draw() doesn't re-walk the parent chain (equivalent to
    // calculateFinalAngle/calculateFinalScale, computed once per bone per draw -> O(N) instead of O(N*depth)).
    private Object worldFrame;
    private long worldRevision = -1;
    private Quaternion cachedWorldRotation;
    private Point cachedWorldScale;

    public ModelBoneImpl(Point pivot, String name, Point rotation, GenericModel model, float scale) {
        this.name = name;
        this.rotation = rotation;
        this.model = model;

        this.diff = model.getDiff(name);
        this.offset = model.getOffset(name);

        if (this.diff != null) this.pivot = pivot.add(this.diff);
        else this.pivot = pivot;

        this.items = ModelEngine.getItems(model.getId(), name);
        this.scale = scale;
    }

    @Override
    public BoneEntity getEntity() {
        return stand;
    }

    @Override
    public ModelBone getParent() {
        return parent;
    }

    @Override
    public void setParent(ModelBone parent) {
        if (this.parent != parent) invalidatePosePrediction();
        this.parent = parent;
    }

    @Override
    public String getName() {
        return this.name;
    }

    @Override
    public void setGlobalScale(float scale) {
        this.scale = scale;
    }

    public Point calculateGlobalRotation(Point endPos) {
        return model.getGlobalDisplayRotation().transform(endPos.sub(model.getPivot())).add(model.getPivot());
    }

    public Point calculateRotation(Point p, Point rotation, Point pivot) {
        Point position = p.sub(pivot);
        return ModelMath.rotate(position, rotation).add(pivot);
    }

    @Override
    public Point calculateScale(Point p, Point scale, Point pivot) {
        Point position = p.sub(pivot);
        return position.mul(scale).add(pivot);
    }

    private Object transformFrame;
    private long transformRevision = -1;
    private final BoneTransform localTransform = new BoneTransform();
    private final BoneTransform worldTransform = new BoneTransform();
    private ModelBone transformAncestor;
    // An extension may override applyTransform; its operation must remain in the parent chain.
    private static final ClassValue<Boolean> STANDARD_TRANSFORM = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("applyTransform", Point.class).getDeclaringClass() == ModelBoneImpl.class;
            } catch (NoSuchMethodException impossible) {
                throw new AssertionError(impossible);
            }
        }
    };
    private static final ClassValue<Boolean> STANDARD_GLOBAL_TRANSFORM = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {return type.getMethod("calculateGlobalRotation",Point.class).getDeclaringClass()==ModelBoneImpl.class;}
            catch(NoSuchMethodException impossible){throw new AssertionError(impossible);}
        }
    };
    /** Only the built-in affine path permits deriving a box from three transformed edges. */
    protected final boolean hasStandardAffineTransform() {
        if(!STANDARD_TRANSFORM.get(getClass()) || !STANDARD_GLOBAL_TRANSFORM.get(getClass()))return false;
        worldTransform();return transformAncestor==null;
    }

    private BoneTransform worldTransform() {
        Object frame = drawFrame.get();
        long rev = globalInvalidation.get();
        if (transformFrame == frame && transformRevision == rev) return worldTransform;
        Point rotation = getPropagatedRotation();
        Point scale = getPropagatedScale();
        Point pivot = this.diff == null ? this.pivot : this.pivot.sub(this.diff);
        Point animTrans = Vec.ZERO;
        boolean hasLayerTrans = false;
        for (BoneAnimation animation : allAnimations) {
            if (animation == null || !animation.isPlaying() || animation.getType() != AnimationType.TRANSLATION) continue;
            if (animation.isLayer()) {
                hasLayerTrans = true;
                continue;
            }
            double w = animation.weight();
            if (w != 0) animTrans = animTrans.add(animation.getTransform().mul(w));
        }
        if (hasLayerTrans) {
            List<BoneAnimation> overrideLayers = new ArrayList<>();
            List<BoneAnimation> additiveLayers = new ArrayList<>();
            for (BoneAnimation animation : allAnimations) {
                if (animation == null || !animation.isPlaying() || animation.getType() != AnimationType.TRANSLATION || !animation.isLayer()) continue;
                if (animation.isAdditive()) additiveLayers.add(animation);
                else overrideLayers.add(animation);
            }
            if (overrideLayers.size() > 1) overrideLayers.sort(java.util.Comparator.comparingInt(BoneAnimation::layerPriority));
            for (BoneAnimation animation : overrideLayers) {
                double w = Math.clamp(animation.weight(), 0.0, 1.0);
                if (w != 0) animTrans = w == 1.0 ? animation.getTransform() : lerpPoint(animTrans, animation.getTransform(), w);
            }
            for (BoneAnimation animation : additiveLayers) {
                double w = animation.weight();
                if (w != 0) animTrans = animTrans.add(animation.getTransform().mul(w));
            }
        }
        Point translation = animTrans.isZero() ? proceduralTranslation : proceduralTranslation.add(animTrans);
        localTransform.set(rotation, scale, pivot, translation);
        if (parent instanceof ModelBoneImpl bone && STANDARD_TRANSFORM.get(bone.getClass())) {
            bone.worldTransform().multiply(localTransform, worldTransform);
            transformAncestor = bone.transformAncestor;
        } else {
            worldTransform.set(localTransform);
            transformAncestor = parent;
        }
        transformFrame = frame;
        transformRevision = rev;
        return worldTransform;
    }

    public Point applyTransform(Point p) {
        Point result = worldTransform().apply(p);
        return transformAncestor == null ? result : transformAncestor.applyTransform(result);
    }

    /** Compute propagated rotation AND scale once per draw frame (single pass over allAnimations). */
    private void computePropagated() {
        Object frame = drawFrame.get();
        long rev = globalInvalidation.get();
        if (this.propFrame == frame && this.propRevision == rev) return;
        Point rot = Vec.ZERO;
        Point scale = Vec.ONE;
        boolean hasLayers = false;
        for (BoneAnimation currentAnimation : this.allAnimations) {
            if (currentAnimation != null && currentAnimation.isPlaying()) {
                if (currentAnimation.isLayer()) {
                    hasLayers = true;
                    continue;
                }
                AnimationType type = currentAnimation.getType();
                double w = currentAnimation.weight(); // blend weight
                if (type == AnimationType.ROTATION) {
                    rot = rot.add(currentAnimation.getTransform().mul(w));
                } else if (type == AnimationType.SCALE) {
                    Point t = currentAnimation.getTransform();
                    scale = scale.mul(Vec.ONE.add(t.sub(Vec.ONE).mul(w))); // lerp(ONE, t, w)
                }
            }
        }
        if (hasLayers) {
            List<BoneAnimation> overrideLayers = new ArrayList<>();
            List<BoneAnimation> additiveLayers = new ArrayList<>();
            for (BoneAnimation currentAnimation : this.allAnimations) {
                if (currentAnimation == null || !currentAnimation.isPlaying() || !currentAnimation.isLayer()) continue;
                if (currentAnimation.isAdditive()) additiveLayers.add(currentAnimation);
                else overrideLayers.add(currentAnimation);
            }
            if (overrideLayers.size() > 1) overrideLayers.sort(java.util.Comparator.comparingInt(BoneAnimation::layerPriority));
            for (BoneAnimation currentAnimation : overrideLayers) {
                double w = Math.clamp(currentAnimation.weight(), 0.0, 1.0);
                if (w == 0) continue;
                AnimationType type = currentAnimation.getType();
                if (type == AnimationType.ROTATION) {
                    rot = w == 1.0 ? currentAnimation.getTransform() : lerpPoint(rot, currentAnimation.getTransform(), w);
                } else if (type == AnimationType.SCALE) {
                    scale = w == 1.0 ? currentAnimation.getTransform() : lerpPoint(scale, currentAnimation.getTransform(), w);
                }
            }
            for (BoneAnimation currentAnimation : additiveLayers) {
                double w = currentAnimation.weight();
                if (w == 0) continue;
                AnimationType type = currentAnimation.getType();
                if (type == AnimationType.ROTATION) {
                    rot = rot.add(currentAnimation.getTransform().mul(w));
                } else if (type == AnimationType.SCALE) {
                    Point t = currentAnimation.getTransform();
                    scale = scale.mul(Vec.ONE.add(t.sub(Vec.ONE).mul(w)));
                }
            }
        }
        this.cachedPropagatedRotation = this.rotation.add(rot).add(proceduralRotation);
        this.cachedPropagatedScale = scale.mul(proceduralScale);
        this.propFrame = frame;
        this.propRevision = rev;
    }

    public Point getPropagatedRotation() {
        computePropagated();
        return this.cachedPropagatedRotation;
    }

    @Override
    public Point getPropagatedScale() {
        computePropagated();
        return this.cachedPropagatedScale;
    }

    @Override
    public Point calculateFinalScale(Point q) {
        if (this.parent != null) {
            Point pq = parent.calculateFinalScale(parent.getPropagatedScale());
            q = pq.mul(q);
        }

        return q;
    }

    public Quaternion calculateFinalAngle(Quaternion q) {
        if (this.parent != null) {
            Quaternion pq = parent.calculateFinalAngle(new Quaternion(parent.getPropagatedRotation()));
            q = pq.multiply(q);
        }

        return q;
    }

    private void computeWorld() {
        Object frame = drawFrame.get();
        long rev = globalInvalidation.get();
        Quaternion localRotation = new Quaternion(getPropagatedRotation());
        Point localScale = getPropagatedScale();
        if (this.parent instanceof ModelBoneImpl p) {
            this.cachedWorldRotation = p.worldRotation().multiply(localRotation);
            this.cachedWorldScale = p.worldScale().mul(localScale);
        } else if (this.parent != null) {
            this.cachedWorldRotation = this.parent.calculateFinalAngle(new Quaternion(this.parent.getPropagatedRotation())).multiply(localRotation);
            this.cachedWorldScale = this.parent.calculateFinalScale(this.parent.getPropagatedScale()).mul(localScale);
        } else {
            this.cachedWorldRotation = localRotation;
            this.cachedWorldScale = localScale;
        }
        this.worldFrame = frame;
        this.worldRevision = rev;
    }

    /** Memoized world rotation — equals {@code calculateFinalAngle(new Quaternion(getPropagatedRotation()))}. */
    public Quaternion worldRotation() {
        if (this.worldFrame != drawFrame.get() || this.worldRevision != globalInvalidation.get()) computeWorld();
        return this.cachedWorldRotation;
    }

    /** Memoized world scale — equals {@code calculateFinalScale(getPropagatedScale())}. */
    public Point worldScale() {
        if (this.worldFrame != drawFrame.get() || this.worldRevision != globalInvalidation.get()) computeWorld();
        return this.cachedWorldScale;
    }

    public void addAnimation(BoneAnimation animation) {
        invalidatePosePrediction();
        this.allAnimations.add(animation);
    }

    @Override
    public void removeAnimation(BoneAnimation animation) {
        if (allAnimations.removeIf(existing -> existing == animation)) invalidatePosePrediction();
    }

    public void addChild(ModelBone child) {
        this.children.add(child);
    }

    @Override
    public void destroy() {
        this.children.forEach(ModelBone::destroy);
        this.children.clear();

        if (this.stand != null) {
            this.stand.remove();
        }
    }

    public CompletableFuture<Void> spawn(Instance instance, Pos position) {
        if (this.offset != null && this.stand != null) {
            this.stand.setNoGravity(true);
            this.stand.setSilent(true);
            return this.stand.setInstance(instance, position);
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public Point getOffset() {
        return this.offset;
    }

    public abstract Pos calculatePosition();

    public abstract Point calculateRotation();

    public abstract Point calculateScale();
}
