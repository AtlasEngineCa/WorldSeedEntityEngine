package ca.atlasengine.multipart.animations;

import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.model_bones.ModelBone;
import ca.atlasengine.multipart.mql.MQLData;
import ca.atlasengine.multipart.mql.MQLEvaluator;

import java.util.*;

@org.jetbrains.annotations.ApiStatus.Internal
public class ModelAnimationClassic implements ModelAnimation {
    private final String name;
    private final int priority;
    private final int animationTime;
    private AnimationHandler.AnimationDirection direction;
    private final Set<BoneAnimation> boneAnimations;
    private final Set<String> animatedBones;
    private final LoopMode loopMode;
    private final boolean looping;
    private final double startDelaySeconds;
    private final double loopDelaySeconds;
    private final double startDelayTicks;
    private final double loopDelayTicks;
    private final double clipBlendWeight;
    private final boolean override;
    private final String animTimeUpdate;
    private final List<AnimationMarker> markers;
    private final Map<String, VisibilityTrack> visibilityTracks;

    private double effectTick = -1.0; // standalone playback clock so effects-only / visibility-only animations still run
    private double effectStartDelayRemaining = 0.0;
    private double effectLoopDelayRemaining = 0.0;
    private double weight = 1.0;
    private double targetWeight = 1.0;
    private double weightStep = 0.0;
    private double speed = 1.0;

    public ModelAnimationClassic(String name, int animationTime, int priority, Collection<BoneAnimation> animationSet, Set<String> animatedBones, boolean looping) {
        this(name, animationTime, priority, animationSet, animatedBones,
                looping ? LoopMode.LOOP : LoopMode.ONCE, 0.0, 0.0, 1.0, false, null, List.of(), Map.of());
    }

    public ModelAnimationClassic(String name, int animationTime, int priority, Collection<BoneAnimation> animationSet,
                                 Set<String> animatedBones, LoopMode loopMode,
                                 double startDelaySeconds, double loopDelaySeconds,
                                 double clipBlendWeight, boolean override,
                                 String animTimeUpdate,
                                 List<AnimationMarker> markers,
                                 Map<String, VisibilityTrack> visibilityTracks) {
        this.direction = AnimationHandler.AnimationDirection.PAUSE;
        this.animationTime = animationTime;
        // Keep the caller's order (Set.copyOf iterates by identity hash): channels attach to
        // bones in it, and identical models must order their channels identically.
        this.boneAnimations = Collections.unmodifiableSet(new LinkedHashSet<>(animationSet));
        this.animatedBones = Collections.unmodifiableSet(new LinkedHashSet<>(animatedBones));
        this.name = name;
        this.priority = priority;
        this.loopMode = loopMode == null ? LoopMode.ONCE : loopMode;
        this.looping = this.loopMode == LoopMode.LOOP;
        this.startDelaySeconds = Math.max(0.0, Double.isFinite(startDelaySeconds) ? startDelaySeconds : 0.0);
        this.loopDelaySeconds = Math.max(0.0, Double.isFinite(loopDelaySeconds) ? loopDelaySeconds : 0.0);
        this.startDelayTicks = this.startDelaySeconds * 20.0;
        this.loopDelayTicks = this.loopDelaySeconds * 20.0;
        this.clipBlendWeight = (Double.isFinite(clipBlendWeight) && clipBlendWeight >= 0.0) ? clipBlendWeight : 1.0;
        this.override = override;
        this.animTimeUpdate = (animTimeUpdate != null && !animTimeUpdate.isBlank()) ? animTimeUpdate.trim() : null;
        this.markers = markers == null || markers.isEmpty() ? List.of() : List.copyOf(markers);
        this.visibilityTracks = visibilityTracks == null || visibilityTracks.isEmpty()
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(visibilityTracks));
        if (this.clipBlendWeight != 1.0) {
            this.boneAnimations.forEach(b -> b.setWeight(this.weight * this.clipBlendWeight));
        }
    }

    Set<BoneAnimation> channels() { return boneAnimations; }

    Map<String, VisibilityTrack> visibilityTracks() { return visibilityTracks; }

    boolean hasVisibilityTracks() { return !visibilityTracks.isEmpty(); }

    boolean isFullWeight() {
        return weight >= 0.999 && targetWeight >= 0.999;
    }

    /** Create an independent layer playback instance sharing this clip's immutable compiled FrameProviders. */
    ModelAnimationClassic createLayerInstance(GenericModel model, String layerClipName, LayerOptions options, int layerPriority) {
        LoopMode effectiveLoop = options.loopMode() != null ? options.loopMode() : this.loopMode;
        Set<String> mask = options.boneMask();

        Set<BoneAnimation> clonedChannels = new LinkedHashSet<>();
        Set<String> layerBones = new LinkedHashSet<>();
        for (BoneAnimation channel : boneAnimations) {
            if (mask != null && !mask.contains(channel.boneName())) continue;
            ModelBone bone = model.getPart(channel.boneName());
            if (bone == null) continue;
            if (channel instanceof BoneAnimationImpl impl) {
                BoneAnimationImpl copy = impl.copyForLayer(bone, effectiveLoop, options.speed(), options.additive(), layerPriority);
                clonedChannels.add(copy);
                layerBones.add(channel.boneName());
            }
        }

        Map<String, VisibilityTrack> layerVis = new LinkedHashMap<>();
        for (var entry : visibilityTracks.entrySet()) {
            if (mask != null && !mask.contains(entry.getKey())) continue;
            layerVis.put(entry.getKey(), entry.getValue());
            layerBones.add(entry.getKey());
        }

        ModelAnimationClassic instance = new ModelAnimationClassic(
                layerClipName, animationTime, layerPriority, clonedChannels, layerBones,
                effectiveLoop, startDelaySeconds, loopDelaySeconds, 1.0, !options.additive(),
                animTimeUpdate, markers, layerVis
        );
        instance.setSpeed(options.speed());
        return instance;
    }

    @Override
    public boolean hasBoneMask(Set<String> excludedBones) {
        return boneAnimations.stream().allMatch(a -> a.isPlaying() != excludedBones.contains(a.boneName()));
    }

    @Override
    public boolean loops() {
        return looping;
    }

    @Override
    public LoopMode loopMode() {
        return loopMode;
    }

    @Override
    public boolean isOverride() {
        return override;
    }

    @Override
    public double blendWeight() {
        return clipBlendWeight;
    }

    @Override
    public double startDelaySeconds() {
        return startDelaySeconds;
    }

    @Override
    public double loopDelaySeconds() {
        return loopDelaySeconds;
    }

    @Override
    public String animTimeUpdate() {
        return animTimeUpdate;
    }

    @Override
    public List<AnimationMarker> getMarkers() {
        return markers;
    }

    @Override
    public int priority() {
        return priority;
    }

    @Override
    public int animationTime() {
        return animationTime;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public AnimationHandler.AnimationDirection direction() {
        return direction;
    }

    @Override
    public void setDirection(AnimationHandler.AnimationDirection direction) {
        this.direction = direction;
        boneAnimations.forEach(a -> a.setDirection(direction));
    }

    @Override
    public double getSpeed() {
        return speed;
    }

    @Override
    public void setSpeed(double speed) {
        if (!Double.isFinite(speed) || speed < 0.0) {
            throw new IllegalArgumentException("Animation speed must be finite and nonnegative: " + speed);
        }
        this.speed = speed;
        boneAnimations.forEach(a -> a.setSpeed(speed));
    }

    @Override
    public void seek(double seconds) {
        if (!Double.isFinite(seconds) || seconds < 0.0) {
            throw new IllegalArgumentException("Seek time must be finite and nonnegative: " + seconds);
        }
        double clamped = animationTime > 0 ? Math.min(seconds, animationTime / 20.0) : seconds;
        this.effectStartDelayRemaining = 0.0;
        this.effectLoopDelayRemaining = 0.0;
        if (this.effectTick >= 0.0) {
            this.effectTick = clamped * 20.0;
        }
        boneAnimations.forEach(a -> a.seek(clamped));
    }

    @Override
    public double currentTimeSeconds() {
        for (BoneAnimation boneAnimation : boneAnimations) {
            if (boneAnimation.isPlaying()) return boneAnimation.getTickPosition() / 20.0;
        }
        return effectTick < 0.0 ? 0.0 : effectTick / 20.0;
    }

    @Override
    public double weight() {
        return weight * clipBlendWeight;
    }

    @Override public double blendRate() { return weight == targetWeight ? 0 : weightStep * clipBlendWeight; }

    /** This clip's blend as it is now, without channels, for predictions on another thread. */
    public ModelAnimationClassic frozen() {
        var copy = new ModelAnimationClassic(name, animationTime, priority, Set.of(), Set.of(), loopMode,
                startDelaySeconds, loopDelaySeconds, clipBlendWeight, override, null, List.of(), Map.of());
        copy.weight = weight;
        copy.targetWeight = targetWeight;
        copy.weightStep = weightStep;
        return copy;
    }

    @Override
    public double sampleWeight(double ticksAhead) {
        if (!Double.isFinite(ticksAhead) || ticksAhead < 0)
            throw new IllegalArgumentException("Prediction must use a finite nonnegative tick offset");
        double predicted = weight + weightStep * ticksAhead;
        double envelope = weightStep >= 0 ? Math.min(targetWeight, predicted) : Math.max(targetWeight, predicted);
        return envelope * clipBlendWeight;
    }

    @Override public double nextWeightBoundary(double ticksAhead) {
        if (!Double.isFinite(ticksAhead) || ticksAhead < 0)
            throw new IllegalArgumentException("Invalid prediction offset");
        if (weight == targetWeight) return Double.POSITIVE_INFINITY;
        double endpoint=(targetWeight-weight)/weightStep;
        // blendTo accepts an integer duration; repeated floating-point weight additions can
        // otherwise turn the same endpoint into 5.999999999999998 and break window partitioning.
        double rounded=Math.rint(endpoint);
        if(Math.abs(endpoint-rounded)<1e-9)endpoint=rounded;
        return endpoint>ticksAhead ? endpoint : Double.POSITIVE_INFINITY;
    }

    @Override
    public void setWeight(double w) {
        if (!Double.isFinite(w)) throw new IllegalArgumentException("Animation weight must be finite");
        if (targetWeight != w || weightStep != 0) boneAnimations.forEach(BoneAnimation::invalidatePrediction);
        this.weight = w;
        this.targetWeight = w;
        this.weightStep = 0;
        double effective = w * clipBlendWeight;
        boneAnimations.forEach(b -> b.setWeight(effective));
    }

    @Override
    public void blendTo(double target, int ticks) {
        if (!Double.isFinite(target)) throw new IllegalArgumentException("Animation target weight must be finite");
        boneAnimations.forEach(BoneAnimation::invalidatePrediction);
        this.targetWeight = target;
        this.weightStep = ticks <= 0 ? (target - weight) : (target - weight) / ticks;
        if (ticks <= 0) setWeight(target);
    }

    @Override
    public boolean fadedOut() {
        return weight <= 0.001 && targetWeight <= 0.001;
    }

    @Override
    public void stop() {
        boneAnimations.forEach(BoneAnimation::stop);
        this.effectTick = -1.0;
        this.effectStartDelayRemaining = 0.0;
        this.effectLoopDelayRemaining = 0.0;
    }

    @Override
    public void stop(Set<String> animatedBones) { //Only stop bones that are in the new playOnce animation
        boneAnimations.forEach(boneAnimation -> {
            if (animatedBones.contains(boneAnimation.boneName())) {
                boneAnimation.stop();
            }
        });
    }

    @Override
    public void play(boolean resume) {
        if (resume) {
            Optional<Double> tickPos = boneAnimations.stream().filter(BoneAnimation::isPlaying).findFirst().map(BoneAnimation::getTickPosition);
            if (tickPos.isPresent()) {
                double t = tickPos.get();
                // stop(mask) resets each stopped channel's direction. Restore the owner's
                // playback direction as well as its phase before bringing that channel back.
                boneAnimations.forEach(boneAnimation -> {
                    boneAnimation.setDirection(direction);
                    if (boneAnimation instanceof BoneAnimationImpl impl) impl.resumeAt(t);
                    else boneAnimation.resume((short) Math.floor(t));
                });
                return;
            }
            if (boneAnimations.isEmpty() && this.effectTick >= 0.0) {
                return;
            }
        }
        double effective = this.weight * this.clipBlendWeight;
        boneAnimations.forEach(boneAnimation -> {
            boneAnimation.setDirection(direction);
            boneAnimation.setSpeed(speed);
            boneAnimation.setWeight(effective);
            boneAnimation.play();
        });
        this.effectStartDelayRemaining = this.startDelayTicks;
        this.effectLoopDelayRemaining = 0.0;
        this.effectTick = (direction == AnimationHandler.AnimationDirection.BACKWARD && animationTime > 0)
                ? animationTime : 0.0;
    }

    @Override
    public void tick() {
        boneAnimations.forEach(BoneAnimation::tick);
        if (weight != targetWeight) {
            weight += weightStep;
            if ((weightStep >= 0 && weight >= targetWeight) || (weightStep < 0 && weight <= targetWeight)) {
                weight = targetWeight;
                weightStep = 0;
            }
            double effective = weight * clipBlendWeight;
            boneAnimations.forEach(b -> {
                if (b instanceof BoneAnimationImpl standard) standard.advanceWeight(effective);
                else b.setWeight(effective);
            });
        }
        if (effectTick >= 0.0 && direction != AnimationHandler.AnimationDirection.PAUSE && speed > 0.0) {
            if (effectStartDelayRemaining > 0.0) {
                effectStartDelayRemaining -= speed;
                if (effectStartDelayRemaining <= 1e-9) effectStartDelayRemaining = 0.0;
                return;
            }
            if (effectLoopDelayRemaining > 0.0) {
                effectLoopDelayRemaining -= speed;
                if (effectLoopDelayRemaining <= 1e-9) {
                    effectLoopDelayRemaining = 0.0;
                    effectTick = (direction == AnimationHandler.AnimationDirection.FORWARD) ? 0.0 : animationTime;
                }
                return;
            }
            if (direction == AnimationHandler.AnimationDirection.FORWARD) {
                effectTick += speed;
                if (restartsAtOnce()) {
                    effectTick %= animationTime;
                } else if (effectTick > animationTime && animationTime != 0) {
                    effectTick = animationTime;
                    if (looping) effectLoopDelayRemaining = loopDelayTicks;
                }
            } else if (direction == AnimationHandler.AnimationDirection.BACKWARD) {
                if (animationTime != 0) {
                    effectTick -= speed;
                    if (effectTick < 0.0) {
                        if (restartsAtOnce()) {
                            effectTick = effectTick % animationTime + animationTime;
                        } else {
                            effectTick = 0.0;
                            if (looping) effectLoopDelayRemaining = loopDelayTicks;
                        }
                    }
                } else {
                    effectTick += speed;
                }
            }
        }
    }

    /** A loop without a pause between its rounds; it starts over exactly {@code animationTime} ticks in. */
    private boolean restartsAtOnce() { return looping && animationTime > 0 && loopDelayTicks == 0.0; }

    @Override
    public int currentTick() {
        for (BoneAnimation boneAnimation : boneAnimations) {
            if (boneAnimation.isPlaying()) return boneAnimation.getTick();
        }
        return effectTick < 0.0 ? -1 : (int) Math.floor(effectTick);
    }

    @Override public boolean isPlaying() {
        return boneAnimations.isEmpty() ? effectTick >= 0.0 : boneAnimations.stream().anyMatch(BoneAnimation::isPlaying);
    }

    public Set<String> getAnimatedBones() {
        return animatedBones;
    }

    /** Per-bone visibility keyframe track supporting constant booleans and Molang expressions. */
    static final class VisibilityTrack {
        private final TreeMap<Double, VisibilityPoint> keyframes;

        VisibilityTrack(TreeMap<Double, VisibilityPoint> keyframes) {
            this.keyframes = keyframes;
        }

        boolean evaluate(double timeSeconds, Map<String, Double> variables) {
            if (keyframes.isEmpty()) return true;
            var entry = keyframes.floorEntry(timeSeconds);
            if (entry == null) entry = keyframes.firstEntry();
            return entry.getValue().evaluate(timeSeconds, variables);
        }
    }

    record VisibilityPoint(Boolean constant, MQLEvaluator expression) {
        boolean evaluate(double timeSeconds, Map<String, Double> variables) {
            if (constant != null) return constant;
            MQLData data = new MQLData();
            data.setTime(timeSeconds);
            data.setLifeTime(timeSeconds);
            data.setVariables(variables);
            return expression.evaluate(data) != 0.0;
        }
    }
}
