package ca.atlasengine.multipart.animations;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelLoader;
import ca.atlasengine.multipart.model_bones.ModelBone;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl;
import ca.atlasengine.multipart.mql.MQLPoint;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

@org.jetbrains.annotations.ApiStatus.Internal
public class BoneAnimationImpl implements BoneAnimation {
    private static final Set<String> LERP_MODES = Set.of("linear", "step", "catmullrom", "bezier");
    private static final Set<String> KEYFRAME_FIELDS = Set.of(
            "pre", "post", "lerp_mode",
            "bezier_left_time", "bezier_left_value",
            "bezier_right_time", "bezier_right_value"
    );
    private static final Set<String> VECTOR_AXES = Set.of("x", "y", "z");

    private final ModelLoader.AnimationType type;

    private final FrameProvider frameProvider;
    private final Runnable predictionInvalidation;
    private final Supplier<Map<String, Double>> variablesSupplier;
    private final LongSupplier variableRevisionSupplier;
    private final int length;
    private final String name;
    private final String boneName;
    private final LoopMode loopMode;
    private final boolean looping;
    private final double startDelayTicks;
    private final double loopDelayTicks;
    private final String animTimeUpdate;
    private final ca.atlasengine.multipart.mql.MQLEvaluator animTimeUpdateEval;
    private final boolean layer;
    private final boolean additive;
    private final int layerPriority;

    private volatile double weight = 1.0;
    private double speed = 1.0;
    private boolean playing = false;
    private double tick = 0.0;
    private double startDelayRemaining = 0.0;
    private double loopDelayRemaining = 0.0;
    private double observedTick = Double.NaN;
    private long observedVarRevision = Long.MIN_VALUE;
    private Point observedTransform;
    private AnimationHandler.AnimationDirection direction = AnimationHandler.AnimationDirection.FORWARD;

    BoneAnimationImpl(String modelName, String animationName, String boneName, ModelBone bone, JsonElement keyframes, ModelLoader.AnimationType animationType, double length, boolean looping) {
        this(modelName, animationName, boneName, bone, keyframes, animationType, length, looping, true);
    }

    BoneAnimationImpl(String modelName, String animationName, String boneName, ModelBone bone, JsonElement keyframes,
                      ModelLoader.AnimationType animationType, double length, boolean looping, boolean attach) {
        this(modelName, animationName, boneName, bone, keyframes, animationType, length, looping, attach, false);
    }

    /** @param loaderOwned the keyframes are part of an animation file the loader keeps unchanged */
    BoneAnimationImpl(String modelName, String animationName, String boneName, ModelBone bone, JsonElement keyframes,
                      ModelLoader.AnimationType animationType, double length, boolean looping, boolean attach, boolean loaderOwned) {
        this(modelName, animationName, boneName, bone, keyframes, animationType, length,
                looping ? LoopMode.LOOP : LoopMode.ONCE, 0.0, 0.0, attach, loaderOwned);
    }

    BoneAnimationImpl(String modelName, String animationName, String boneName, ModelBone bone, JsonElement keyframes,
                      ModelLoader.AnimationType animationType, double length, LoopMode loopMode,
                      double startDelayTicks, double loopDelayTicks, boolean attach, boolean loaderOwned) {
        this(modelName, animationName, boneName, bone, keyframes, animationType, length, loopMode,
                startDelayTicks, loopDelayTicks, null, attach, loaderOwned);
    }

    BoneAnimationImpl(String modelName, String animationName, String boneName, ModelBone bone, JsonElement keyframes,
                      ModelLoader.AnimationType animationType, double length, LoopMode loopMode,
                      double startDelayTicks, double loopDelayTicks, String animTimeUpdate,
                      boolean attach, boolean loaderOwned) {
        this.predictionInvalidation = bone instanceof ModelBoneImpl standard
                ? standard::invalidatePosePrediction : () -> {};
        GenericModel ownerModel = resolveOwnerModel(bone);
        this.variablesSupplier = ownerModel != null ? ownerModel::getMolangVariables : Map::of;
        this.variableRevisionSupplier = ownerModel instanceof GenericModelImpl std ? std::proceduralPoseRevision : () -> 0L;
        this.type = animationType;
        this.length = length == 0 ? 0 : Math.max(1, (int) Math.round(length * 20.0));
        this.name = animationName;
        this.boneName = boneName;
        this.loopMode = loopMode == null ? LoopMode.ONCE : loopMode;
        this.looping = this.loopMode == LoopMode.LOOP;
        this.startDelayTicks = Math.max(0.0, Double.isFinite(startDelayTicks) ? startDelayTicks : 0.0);
        this.loopDelayTicks = Math.max(0.0, Double.isFinite(loopDelayTicks) ? loopDelayTicks : 0.0);
        this.animTimeUpdate = (animTimeUpdate != null && !animTimeUpdate.isBlank()) ? animTimeUpdate.trim() : null;
        this.animTimeUpdateEval = this.animTimeUpdate != null ? MQLPoint.compileExpression(this.animTimeUpdate) : null;
        this.layer = false;
        this.additive = false;
        this.layerPriority = 0;

        java.util.function.Function<JsonElement, FrameProvider> compile =
                snapshot -> length == 0 ? computeMathTransforms(snapshot) : computeCachedTransforms(snapshot);
        this.frameProvider = loaderOwned
                ? ModelLoader.cachedOwnFrames(type, this.length, length == 0, keyframes, compile)
                : ModelLoader.cachedFrames(type, this.length, length == 0, keyframes, compile);
        if (attach) bone.addAnimation(this);
    }

    /** Internal constructor sharing an already-compiled immutable {@link FrameProvider} for a layer instance or a frozen copy. */
    private BoneAnimationImpl(BoneAnimationImpl template, ModelBone bone, LoopMode layerLoopMode,
                              double layerSpeed, boolean layer, boolean additive, int layerPriority) {
        this.predictionInvalidation = bone instanceof ModelBoneImpl standard
                ? standard::invalidatePosePrediction : () -> {};
        GenericModel ownerModel = resolveOwnerModel(bone);
        this.variablesSupplier = ownerModel != null ? ownerModel::getMolangVariables : Map::of;
        this.variableRevisionSupplier = ownerModel instanceof GenericModelImpl std ? std::proceduralPoseRevision : () -> 0L;
        this.type = template.type;
        this.frameProvider = template.frameProvider;
        this.length = template.length;
        this.name = template.name;
        this.boneName = template.boneName;
        this.loopMode = layerLoopMode != null ? layerLoopMode : template.loopMode;
        this.looping = this.loopMode == LoopMode.LOOP;
        this.startDelayTicks = template.startDelayTicks;
        this.loopDelayTicks = template.loopDelayTicks;
        this.animTimeUpdate = template.animTimeUpdate;
        this.animTimeUpdateEval = template.animTimeUpdateEval;
        this.layer = layer;
        this.additive = additive;
        this.layerPriority = layerPriority;
        this.speed = layerSpeed;
    }

    BoneAnimationImpl copyForLayer(ModelBone bone, LoopMode layerLoopMode, double layerSpeed, boolean additive, int layerPriority) {
        return new BoneAnimationImpl(this, bone, layerLoopMode, layerSpeed, true, additive, layerPriority);
    }

    @Override public BoneAnimation frozen() {
        if (predictionCacheKey(0) == null) return null;
        var copy = new BoneAnimationImpl(this, null, loopMode, speed, layer, additive, layerPriority);
        copy.weight = weight;
        copy.playing = playing;
        copy.tick = tick;
        copy.startDelayRemaining = startDelayRemaining;
        copy.loopDelayRemaining = loopDelayRemaining;
        copy.direction = direction;
        return copy;
    }

    private static GenericModel resolveOwnerModel(ModelBone bone) {
        return bone instanceof ModelBoneImpl impl ? impl.ownerModel() : null;
    }

    public ModelLoader.AnimationType getType() {
        return type;
    }

    public boolean isPlaying() {
        return playing;
    }

    @Override
    public boolean isLayer() {
        return layer;
    }

    @Override
    public boolean isAdditive() {
        return additive;
    }

    @Override
    public int layerPriority() {
        return layerPriority;
    }

    public LoopMode loopMode() {
        return loopMode;
    }

    public double startDelayTicks() {
        return startDelayTicks;
    }

    public double loopDelayTicks() {
        return loopDelayTicks;
    }

    @Override
    public double weight() {
        return weight;
    }

    @Override
    public void setWeight(double weight) {
        if (this.weight != weight) invalidatePrediction();
        this.weight = weight;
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
        if (this.speed != speed) {
            this.speed = speed;
            invalidatePrediction();
        }
    }

    @Override
    public void seek(double seconds) {
        if (!Double.isFinite(seconds) || seconds < 0.0) {
            throw new IllegalArgumentException("Seek time must be finite and nonnegative: " + seconds);
        }
        double targetTick = seconds * 20.0;
        if (length > 0) targetTick = Math.clamp(targetTick, 0.0, (double) length);
        this.startDelayRemaining = 0.0;
        this.loopDelayRemaining = 0.0;
        this.tick = targetTick;
        this.observedTransform = null;
        invalidatePrediction();
    }

    @Override public void invalidatePrediction() { predictionInvalidation.run(); }

    /** Known blend advancement belongs to the existing prediction, not a new API revision. */
    void advanceWeight(double weight) { this.weight = weight; }

    public void tick() {
        if (!playing || direction == AnimationHandler.AnimationDirection.PAUSE || speed == 0.0) return;

        if (startDelayRemaining > 0.0) {
            startDelayRemaining -= speed;
            if (startDelayRemaining <= 1e-9) {
                startDelayRemaining = 0.0;
            }
            observedTransform = null;
            return;
        }

        if (loopDelayRemaining > 0.0) {
            loopDelayRemaining -= speed;
            if (loopDelayRemaining <= 1e-9) {
                loopDelayRemaining = 0.0;
                tick = (direction == AnimationHandler.AnimationDirection.FORWARD) ? 0.0 : length;
                observedTransform = null;
            }
            return;
        }

        if (animTimeUpdateEval != null) {
            ca.atlasengine.multipart.mql.MQLData data = new ca.atlasengine.multipart.mql.MQLData();
            double curSec = tick * 0.05;
            data.setTime(curSec);
            data.setLifeTime(curSec);
            data.setVariables(variablesSupplier.get());
            double nextSec = animTimeUpdateEval.evaluate(data);
            if (Double.isFinite(nextSec)) {
                double nextTick = nextSec * 20.0;
                if (length != 0) {
                    if (nextTick > length) {
                        nextTick = looping ? mod(nextTick, length) : length;
                    } else if (nextTick < 0.0) {
                        nextTick = looping ? mod(nextTick, length) : 0.0;
                    }
                }
                tick = nextTick;
                observedTransform = null;
            }
            return;
        }

        if (direction == AnimationHandler.AnimationDirection.FORWARD) {
            tick += speed;
            if (length == 0) {
                // See wrapProcedural
                if (tick > Short.MAX_VALUE) tick = wrapProcedural(tick, false);
            } else if (restartsAtOnce()) {
                tick = mod(tick, length);
            } else if (tick > length) {
                if (looping) {
                    tick = length;
                    loopDelayRemaining = loopDelayTicks;
                } else {
                    tick = length; // hold last frame
                }
            }
        } else if (direction == AnimationHandler.AnimationDirection.BACKWARD) {
            tick -= speed;
            if (length == 0) {
                if (tick < Short.MIN_VALUE) tick = wrapProcedural(tick, true);
            } else if (restartsAtOnce()) {
                tick = mod(tick, length);
            } else if (tick < 0.0) {
                if (looping) {
                    tick = 0.0;
                    loopDelayRemaining = loopDelayTicks;
                } else {
                    tick = 0.0; // hold first frame
                }
            }
        }
    }

    private Point identity() {
        return switch (this.type) {
            case ROTATION, TRANSLATION -> Vec.ZERO;
            case SCALE -> Vec.ONE;
        };
    }

    public Point getTransform() {
        if (!this.playing || this.startDelayRemaining > 0.0) return identity();
        // A stochastic channel has one authoritative observation per animation tick.
        // Rendering another model or querying hitboxes must not roll a second value.
        long varRev = frameProvider.supportsPredictionCache() ? 0L : variableRevisionSupplier.getAsLong();
        if (observedTransform == null || observedTick != tick || observedVarRevision != varRev) {
            Map<String, Double> vars = frameProvider.supportsPredictionCache() ? Map.of() : variablesSupplier.get();
            observedTransform = frameAt(tick, vars);
            observedTick = tick;
            observedVarRevision = varRev;
        }
        return observedTransform;
    }

    public Point getTransformAtTime(int time) {
        return this.frameProvider.getFrame(time);
    }

    @Override public boolean requiresExactExpression(){return playing && startDelayRemaining <= 0.0 && frameProvider.requiresExactExpression();}

    @Override public ca.atlasengine.multipart.mql.ShaderExpression[] shaderExpressions() {
        return shaderExpressions(0);
    }
    @Override public ca.atlasengine.multipart.mql.ShaderExpression[] shaderExpressions(double ticksAhead) {
        if(!playing || length!=0 || speed != 1.0 || startDelayRemaining > 0.0 || loopDelayTicks > 0.0 || animTimeUpdateEval != null
                || !(ticksAhead>=0) || ticksAhead!=Math.rint(ticksAhead))return null;
        if(direction==AnimationHandler.AnimationDirection.PAUSE)return frameProvider.shaderExpressions((int) tick,0);
        double phase=ticksAhead==0?tick:predictedPhase(ticksAhead);
        if(phase!=Math.rint(phase))return null;
        return frameProvider.shaderExpressions((int)phase,direction==AnimationHandler.AnimationDirection.BACKWARD?-1:1);
    }

    @Override
    public Point sampleTransform(double ticksAhead) {
        if (!Double.isFinite(ticksAhead) || ticksAhead < 0)
            throw new IllegalArgumentException("Prediction must use a finite nonnegative tick offset");
        if (!playing || direction == AnimationHandler.AnimationDirection.PAUSE || speed == 0.0 || ticksAhead == 0)
            return getTransform();
        double delta = ticksAhead * speed;
        if (startDelayRemaining > 0.0) {
            if (delta < startDelayRemaining) return identity();
            delta -= startDelayRemaining;
        }
        double phase = predictedPhaseFromDelta(delta);
        Map<String, Double> vars = frameProvider.supportsPredictionCache() ? Map.of() : variablesSupplier.get();
        return frameAt(phase, vars);
    }

    /**
     * The frame at a phase. A loop starts over exactly {@code length} ticks after it began, so its
     * first frame stands in for its last. Most loops end on the pose they began with; for one that
     * does not, the last tick moves over to the first frame, as the client does between two ticks.
     */
    private Point frameAt(double phase, Map<String, Double> vars) {
        Point frame = frameProvider.getFrame(phase, vars);
        double over = phase - (length - 1);
        if (!restartsAtOnce() || over <= 0.0) return frame;
        Point gap = restartGap(vars);
        return gap.isZero() ? frame : frame.add(gap.mul(over));
    }
    /** From the frame at the end of a loop to its first one, the short way round for a rotation. */
    private Point restartGap(Map<String, Double> vars) {
        if (restartGap != null) return restartGap;
        Point gap = frameProvider.getFrame(0, vars).sub(frameProvider.getFrame(length, vars));
        if (type == ModelLoader.AnimationType.ROTATION)
            gap = new Vec(Math.IEEEremainder(gap.x(), 360), Math.IEEEremainder(gap.y(), 360), Math.IEEEremainder(gap.z(), 360));
        if (gap.distanceSquared(Vec.ZERO) < 1e-12) gap = Vec.ZERO;
        if (frameProvider.supportsPredictionCache()) restartGap = gap;
        return gap;
    }
    private Point restartGap;
    /** A loop without a pause between its rounds. */
    private boolean restartsAtOnce() { return looping && length > 0 && loopDelayTicks == 0.0; }

    /** Longer than any prediction horizon. */
    private static final int WRAP_GUARD_TICKS=256;
    private record PredictionKey(FrameProvider provider, int length, boolean looping,
                                 AnimationHandler.AnimationDirection direction, boolean playing,
                                 double phase, double speed, double startDelayRemaining,
                                 double loopDelayRemaining, double loopDelayTicks,
                                 boolean layer, boolean additive, int layerPriority) implements ContentKey {
        @Override public boolean writeContent(java.io.DataOutput out) throws java.io.IOException {
            byte[] frames=ModelLoader.contentOf(provider);if(frames==null)return false;
            out.write(frames);out.writeInt(length);out.writeBoolean(looping);out.writeInt(direction.ordinal());out.writeBoolean(playing);
            out.writeDouble(phase);out.writeDouble(speed);out.writeDouble(startDelayRemaining);out.writeDouble(loopDelayRemaining);out.writeDouble(loopDelayTicks);
            out.writeBoolean(layer);out.writeBoolean(additive);out.writeInt(layerPriority);
            return true;
        }
    }
    @Override public Object predictionCacheKey(double ticksAhead) {
        if(!Double.isFinite(ticksAhead)||ticksAhead<0)throw new IllegalArgumentException("Invalid prediction offset");
        if(!frameProvider.supportsPredictionCache() || animTimeUpdateEval != null)return null;
        double delta = ticksAhead * speed;
        double effStartDelay = Math.max(0.0, startDelayRemaining - delta);
        double remainingDelta = Math.max(0.0, delta - startDelayRemaining);
        double phase = !playing ? 0
                : (direction == AnimationHandler.AnimationDirection.PAUSE || speed == 0.0) ? tick
                : predictedPhaseFromDelta(remainingDelta);
        // A periodic expression repeats, so its predictions are shared across periods; but not
        // near the clock wrap, where what follows this phase is different.
        boolean nearWrap=playing && length==0 && direction!=AnimationHandler.AnimationDirection.PAUSE && speed > 0.0
                && (direction==AnimationHandler.AnimationDirection.BACKWARD?phase-Short.MIN_VALUE:Short.MAX_VALUE-phase)<WRAP_GUARD_TICKS;
        return new PredictionKey(frameProvider, length, looping, direction, playing,
                nearWrap ? phase : frameProvider.predictionCachePhase(phase),
                speed, effStartDelay, loopDelayRemaining, loopDelayTicks, layer, additive, layerPriority);
    }

    /**
     * A procedural clock stays inside 16 bits, the range the shaders can hold. When that is full, after
     * 27 minutes, it goes back 28,800 ticks. In those 1,440 seconds every sine of a multiple of 0.25
     * degrees per second makes whole turns, so its motion goes on without a jump.
     * Predictions follow it: the phase stays continuous up to the tick where the wrapped value
     * first appears.
     */
    private static double wrapProcedural(double phase, boolean reverse) {
        final double span = 28800, full = reverse ? 1 - Short.MIN_VALUE : Short.MAX_VALUE + 1;
        double distance = reverse ? -phase : phase;
        if (distance >= full) distance = full - span + mod(distance - full, span);
        return reverse ? -distance : distance;
    }
    private static double mod(double value, double span) { return value - Math.floor(value / span) * span; }

    private double predictedPhase(double ticksAhead) {
        return predictedPhaseFromDelta(ticksAhead * speed);
    }

    private double predictedPhaseFromDelta(double delta) {
        boolean reverse = direction == AnimationHandler.AnimationDirection.BACKWARD;
        if (length == 0) {
            return wrapProcedural(tick + (reverse ? -delta : delta), reverse);
        }
        if (restartsAtOnce()) return mod(reverse ? tick - delta : tick + delta, length);
        double cycle = length + 1.0 + (looping ? loopDelayTicks : 0.0);
        double elapsed;
        if (loopDelayRemaining > 0.0) {
            if (delta < loopDelayRemaining) {
                return reverse ? 0.0 : length;
            }
            elapsed = delta - loopDelayRemaining;
        } else {
            elapsed = (reverse ? length - tick : tick) + delta;
        }
        if (looping) elapsed %= cycle;
        elapsed = Math.min(length, Math.max(0.0, elapsed));
        return reverse ? length - elapsed : elapsed;
    }

    @Override
    public double nextSampleBoundary(double ticksAhead) {
        if (!Double.isFinite(ticksAhead) || ticksAhead < 0)
            throw new IllegalArgumentException("Prediction must use a finite nonnegative tick offset");
        if (!playing || direction == AnimationHandler.AnimationDirection.PAUSE || speed == 0.0) return Double.POSITIVE_INFINITY;

        double delta = ticksAhead * speed;
        if (startDelayRemaining > 0.0) {
            if (delta < startDelayRemaining) {
                return ticksAhead + (startDelayRemaining - delta) / speed;
            }
            delta -= startDelayRemaining;
        }

        boolean reverse = direction == AnimationHandler.AnimationDirection.BACKWARD;
        if (length == 0) {
            double phase = wrapProcedural(tick + (reverse ? -delta : delta), reverse);
            double next = frameProvider.nextFrameBoundary(phase, reverse);
            // The clock wrap is a discontinuity like any other: no curve may span it.
            double wrap = reverse ? phase - (Short.MIN_VALUE - 1) : Short.MAX_VALUE + 1 - phase;
            return ticksAhead + Math.min(wrap, reverse ? phase - next : next - phase) / speed;
        }

        if (restartsAtOnce()) {
            double phase = mod(reverse ? tick - delta : tick + delta, length);
            if (reverse && phase == 0.0) phase = length;
            double next = frameProvider.nextFrameBoundary(phase, reverse);
            double distance = reverse ? Math.min(phase, phase - next) : Math.min(length - phase, next - phase);
            // The move over to a different first frame begins at a corner.
            double corner = reverse ? phase - (length - 1) : length - 1 - phase;
            if (corner > 0.0 && corner < distance && !restartGap(frameProvider.supportsPredictionCache() ? Map.of() : variablesSupplier.get()).isZero())
                distance = corner;
            return ticksAhead + distance / speed;
        }
        double cycle = length + 1.0 + (looping ? loopDelayTicks : 0.0);
        double elapsed;
        if (loopDelayRemaining > 0.0) {
            if (delta < loopDelayRemaining) {
                return ticksAhead + (loopDelayRemaining - delta) / speed;
            }
            elapsed = delta - loopDelayRemaining;
        } else {
            elapsed = (reverse ? length - tick : tick) + delta;
        }
        if (looping) elapsed %= cycle;
        if (elapsed >= length)
            return looping ? ticksAhead + (cycle - elapsed) / speed : Double.POSITIVE_INFINITY;
        double phase = reverse ? length - elapsed : elapsed;
        double next = frameProvider.nextFrameBoundary(phase, reverse);
        double distance = reverse ? phase - next : next - phase;
        return ticksAhead + Math.min(length - elapsed, distance) / speed;
    }

    public void setDirection(AnimationHandler.AnimationDirection direction) {
        if (this.direction != direction) invalidatePrediction();
        this.direction = direction;
    }

    private FrameProvider computeMathTransforms(JsonElement keyframes) {
        return new ComputedFrameProvider(parseChannel(keyframes),type,length);
    }

    private FrameProvider computeCachedTransforms(JsonElement keyframes) {
        return new CachedFrameProvider(length,parseChannel(keyframes),type);
    }

    /** One parser for procedural and finite channels; numeric timestamps are always sorted. */
    public static LinkedHashMap<Double,PointInterpolation> parseChannel(JsonElement channel) {
        if(channel==null || channel.isJsonNull())throw new IllegalArgumentException("Missing animation channel");
        var sorted=new TreeMap<Double,PointInterpolation>();
        if(channel.isJsonObject() && !pointObject(channel.getAsJsonObject())
                && !channel.getAsJsonObject().has("pre") && !channel.getAsJsonObject().has("post")) {
            for(var entry:channel.getAsJsonObject().entrySet()) {
                double time=Double.parseDouble(entry.getKey());
                if(!Double.isFinite(time) || time<0)throw new IllegalArgumentException("Invalid animation keyframe time: "+entry.getKey());
                if(time==0)time=0; // Normalize negative zero and reject duplicate numeric keys.
                if(sorted.putIfAbsent(time,parseKeyframe(entry.getValue()))!=null)
                    throw new IllegalArgumentException("Duplicate animation keyframe time: "+entry.getKey());
            }
        } else sorted.put(0d,parseKeyframe(channel));
        if(sorted.isEmpty())throw new IllegalArgumentException("Empty animation channel");
        return new LinkedHashMap<>(sorted);
    }
    private static boolean pointObject(JsonObject object) {
        return object.has("x") || object.has("y") || object.has("z");
    }
    private static PointInterpolation parseKeyframe(JsonElement element) {
        if(element==null || element.isJsonNull())throw new IllegalArgumentException("Missing keyframe value");
        if(!element.isJsonObject())return new PointInterpolation(parsePoint(element),"linear");
        var object=element.getAsJsonObject();String lerp="linear";
        if(object.has("lerp_mode")) {
            var mode=object.get("lerp_mode");
            if(!mode.isJsonPrimitive() || !mode.getAsJsonPrimitive().isString())throw new IllegalArgumentException("lerp_mode must be a string");
            lerp=mode.getAsString();if(lerp.equals("smooth"))lerp="catmullrom";
            if(!LERP_MODES.contains(lerp))throw new IllegalArgumentException("Unsupported lerp_mode: "+lerp);
        }
        Vec bezierLeftTime = parseBezierVec(object, "bezier_left_time");
        Vec bezierLeftValue = parseBezierVec(object, "bezier_left_value");
        Vec bezierRightTime = parseBezierVec(object, "bezier_right_time");
        Vec bezierRightValue = parseBezierVec(object, "bezier_right_value");

        if(pointObject(object)) {
            MQLPoint pt = parsePoint(object);
            return new PointInterpolation(pt, pt, lerp, bezierLeftTime, bezierLeftValue, bezierRightTime, bezierRightValue);
        }
        for(String key:object.keySet())if(!KEYFRAME_FIELDS.contains(key))
            throw new IllegalArgumentException("Unknown keyframe field: "+key);
        JsonElement pre = object.get("pre"), post = object.get("post");
        if (pre != null && pre.isJsonNull()) pre = null;
        if (post != null && post.isJsonNull()) post = null;
        if (pre == null && post == null) throw new IllegalArgumentException("Keyframe needs pre/post or a vector");
        // Converted Blockbench data represents the arriving/leaving pair as post:[{xyz},{xyz}].
        if(post!=null && post.isJsonArray() && !post.getAsJsonArray().isEmpty()
                && (post.getAsJsonArray().get(0).isJsonObject() || post.getAsJsonArray().get(0).isJsonArray())) {
            var points=post.getAsJsonArray();
            if(points.size()>2 || points.size()<1 || pre!=null && points.size()==2)
                throw new IllegalArgumentException("Ambiguous converted keyframe points");
            MQLPoint first=pre==null?parsePoint(points.get(0)):parsePoint(pre);
            MQLPoint last=points.size()==2?parsePoint(points.get(1)):pre==null?first:parsePoint(points.get(0));
            return new PointInterpolation(first, last, lerp, bezierLeftTime, bezierLeftValue, bezierRightTime, bezierRightValue);
        }
        MQLPoint first=parsePoint(pre==null?post:pre),last=post==null || pre==null?first:parsePoint(post);
        return new PointInterpolation(first, last, lerp, bezierLeftTime, bezierLeftValue, bezierRightTime, bezierRightValue);
    }

    private static Vec parseBezierVec(JsonObject object, String key) {
        if (!object.has(key)) return null;
        JsonElement el = object.get(key);
        if (el == null || el.isJsonNull()) return null;
        if (!el.isJsonArray()) throw new IllegalArgumentException(key + " must be a 3-element array");
        JsonArray arr = el.getAsJsonArray();
        if (arr.size() != 3) throw new IllegalArgumentException(key + " needs exactly three components");
        double[] v = new double[3];
        for (int i = 0; i < 3; i++) {
            JsonElement c = arr.get(i);
            if (c == null || !c.isJsonPrimitive() || c.getAsJsonPrimitive().isBoolean()) {
                throw new IllegalArgumentException(key + " components must be finite numbers");
            }
            double val;
            try {
                val = c.getAsDouble();
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(key + " components must be finite numbers", e);
            }
            if (!Double.isFinite(val)) throw new IllegalArgumentException(key + " components must be finite numbers");
            v[i] = val;
        }
        return new Vec(v[0], v[1], v[2]);
    }

    private static MQLPoint parsePoint(JsonElement element) {
        if (element == null || element.isJsonNull()) throw new IllegalArgumentException("Missing animation vector");
        if (element.isJsonArray()) {
            var vector = element.getAsJsonArray();
            if (vector.size() != 3) throw new IllegalArgumentException("Animation vector needs exactly three components");
            for (var component : vector) validateComponent(component);
            return new MQLPoint(vector);
        }
        if (element.isJsonObject()) {
            var object = element.getAsJsonObject();
            if (!pointObject(object)) throw new IllegalArgumentException("Animation vector needs x/y/z coordinates");
            for (var entry : object.entrySet()) {
                if (entry.getKey().equals("lerp_mode") || KEYFRAME_FIELDS.contains(entry.getKey())) continue;
                if (!VECTOR_AXES.contains(entry.getKey())) throw new IllegalArgumentException("Unknown vector coordinate: " + entry.getKey());
                validateComponent(entry.getValue());
            }
            return new MQLPoint(object);
        }
        // Uniform scalar channels are also legal (notably scale:1).
        validateComponent(element);
        var vector = new JsonArray();
        for (int i = 0; i < 3; i++) vector.add(element);
        return new MQLPoint(vector);
    }
    private static void validateComponent(JsonElement component) {
        if(component==null || !component.isJsonPrimitive() || component.getAsJsonPrimitive().isBoolean())
            throw new IllegalArgumentException("Animation coordinates must be numbers or MoLang strings");
        var primitive=component.getAsJsonPrimitive();
        if(primitive.isString() && primitive.getAsString().isBlank())return;
        try {if(!Double.isFinite(primitive.getAsDouble()))throw new IllegalArgumentException("Animation coordinates must be finite");}
        catch(NumberFormatException expression) {if(!primitive.isString())throw expression;}
    }

    public void stop() {
        if (playing) invalidatePrediction();
        this.observedTransform = null;
        this.tick = 0.0;
        this.startDelayRemaining = 0.0;
        this.loopDelayRemaining = 0.0;
        this.playing = false;
        this.direction = AnimationHandler.AnimationDirection.FORWARD;
    }

    public void play() {
        invalidatePrediction();
        observedTransform = null;
        this.startDelayRemaining = this.startDelayTicks;
        this.loopDelayRemaining = 0.0;
        if (this.direction == AnimationHandler.AnimationDirection.FORWARD) this.tick = 0.0;
        else if (this.direction == AnimationHandler.AnimationDirection.BACKWARD) this.tick = length > 0 ? (length - 1) : 0.0;
        this.playing = true;
    }

    public void resume(short tick) {
        invalidatePrediction();
        observedTransform = null;
        this.startDelayRemaining = 0.0;
        this.loopDelayRemaining = 0.0;
        this.tick = tick;
        this.playing = true;
    }

    public void resumeAt(double tickPos) {
        invalidatePrediction();
        observedTransform = null;
        this.startDelayRemaining = 0.0;
        this.loopDelayRemaining = 0.0;
        this.tick = tickPos;
        this.playing = true;
    }

    public String name() {
        return name;
    }

    public String boneName() {
        return boneName;
    }

    public short getTick() {
        return (short) Math.floor(tick);
    }

    @Override
    public double getTickPosition() {
        return tick;
    }

    /**
     * A keyframe's interpolation data. {@code p} is the primary ("pre") value approached from the left;
     * {@code post} is the value leaving to the right — different from {@code p} only on a discontinuous
     * keyframe (two data points), otherwise the same instance. Optional Bezier tangent handles are
     * relative time/value offsets per axis.
     */
    public record PointInterpolation(MQLPoint p, MQLPoint post, String lerp,
                                     Vec bezierLeftTime, Vec bezierLeftValue,
                                     Vec bezierRightTime, Vec bezierRightValue) {
        public PointInterpolation(MQLPoint p, String lerp) {
            this(p, p, lerp, null, null, null, null);
        }

        public PointInterpolation(MQLPoint p, MQLPoint post, String lerp) {
            this(p, post, lerp, null, null, null, null);
        }
    }
}
