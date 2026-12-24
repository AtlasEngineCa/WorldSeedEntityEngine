package ca.atlasengine.multipart.animations;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.network.packet.server.play.ParticlePacket;
import net.minestom.server.particle.Particle;
import net.minestom.server.sound.SoundEvent;
import net.minestom.server.timer.ExecutionType;
import net.minestom.server.timer.Task;
import net.minestom.server.timer.TaskSchedule;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.ModelLoader;
import ca.atlasengine.multipart.model_bones.ModelBone;
import ca.atlasengine.multipart.mql.MQLData;
import ca.atlasengine.multipart.mql.MQLPoint;
import org.jetbrains.annotations.Nullable;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class AnimationHandlerImpl implements AnimationHandler {
    private static final Logger LOGGER = System.getLogger(AnimationHandlerImpl.class.getName());
    private static final Runnable NO_OP = () -> {};

    private final GenericModel model;
    private final Task task;
    private final Runnable destroyHook = this::destroy;
    private volatile ca.atlasengine.multipart.ModelRenderDriver ownedDriver;
    private final Object schedulerLock = new Object();
    private Task pendingTick;
    private boolean endTickRequested;
    private volatile boolean destroyed;

    private final Map<String, ModelAnimation> animations = new ConcurrentHashMap<>();
    private final LinkedHashMap<String, ModelAnimation> repeating = new LinkedHashMap<>();
    /** The loop requested most recently by the caller; map priority must never pick locomotion state. */
    private ModelAnimation activeRepeating;
    private String playingOnce = null;
    /** Non-null when a {@link LoopMode#HOLD} one-shot has finished its duration and is holding its final frame. */
    private String holdingOnce = null;
    /** stopOnce was called on the playing one-shot: a hold clip ends instead of holding. */
    private boolean playingOnceStopRequested;
    private int playingOnceBlendTicks = 0;
    private boolean playingOnceFadeOutStarted = false;
    /** False while the one-shot only overrides its own bones; such a clip cannot be faded. */
    private boolean playingOnceOverride = true;
    /** A one-shot that a blended one-shot replaced; it keeps rendering until it has faded out. */
    private ModelAnimation fadingOnce;

    private final Map<String, Runnable> callbacks = new ConcurrentHashMap<>();
    private final Map<String, Double> callbackTimers = new ConcurrentHashMap<>();

    /** Concurrent animation layers played via {@link #playLayer(String, String, LayerOptions)}. */
    private final LinkedHashMap<String, ActiveLayer> layers = new LinkedHashMap<>();
    private final Map<BoneAnimation, ModelAnimation> layerAnimationByChannel = new IdentityHashMap<>();
    private int nextLayerSequence = 1;

    /** Tracks bones whose visibility is currently controlled by animation visibility keyframes. */
    private final Map<String, Boolean> visibilityOriginalState = new LinkedHashMap<>();

    private final Map<String, List<AnimationEffect>> effectsByAnimation = new ConcurrentHashMap<>();
    private final Map<String, Integer> lastEffectTick = new ConcurrentHashMap<>();
    private volatile AnimationEffectHandler effectHandler = AnimationHandler.DEFAULT_EFFECT_HANDLER;

    private static final class ActiveLayer {
        final String layerId;
        final String sourceAnimation;
        final ModelAnimationClassic instance;
        final LayerOptions options;
        final int effectivePriority;
        double remainingTicks;
        boolean stopping;

        ActiveLayer(String layerId, String sourceAnimation, ModelAnimationClassic instance,
                    LayerOptions options, int effectivePriority, double remainingTicks) {
            this.layerId = layerId;
            this.sourceAnimation = sourceAnimation;
            this.instance = instance;
            this.options = options;
            this.effectivePriority = effectivePriority;
            this.remainingTicks = remainingTicks;
        }
    }

    public AnimationHandlerImpl(GenericModel model) {
        this(model, true);
    }

    /**
     * Creates a handler; pass {@code scheduleTask = false} to suppress automatic Minestom tick
     * scheduling when stepping ticks manually (for example, in deterministic tests).
     */
    @org.jetbrains.annotations.ApiStatus.Internal
    public AnimationHandlerImpl(GenericModel model, boolean scheduleTask) {
        this.model = model;
        if (model.getParts().isEmpty()) {
            throw new IllegalStateException(
                    "The model must be initialized before creating its AnimationHandler; " +
                            "otherwise animation channels cannot bind to bones.");
        }
        if (model instanceof GenericModelImpl standard) standard.detachFormerClips();
        loadDefaultAnimations();
        if (model instanceof GenericModelImpl standard) {
            standard.addDestroyHook(destroyHook);
            var previousDriver = standard.getRenderDriver();
            try {
                ModelEngine.installRenderDriver(standard, this);
                if (standard.getRenderDriver() != previousDriver) {
                    this.ownedDriver = standard.getRenderDriver();
                }
            } catch (RuntimeException failure) {
                standard.removeDestroyHook(destroyHook);
                throw failure;
            }
        }
        this.task = scheduleTask
                ? MinecraftServer.getSchedulerManager().scheduleTask(this::scheduledTick, TaskSchedule.immediate(), TaskSchedule.tick(1), ExecutionType.TICK_START)
                : null;
    }

    protected void loadDefaultAnimations() {
        JsonObject loadedAnimations = ModelLoader.loadAnimations(model.getId());
        if (loadedAnimations == null || !loadedAnimations.has("animations") || !loadedAnimations.get("animations").isJsonObject()) {
            return;
        }
        // Init animation
        int i = 0;
        loadingOwnAnimations = true;
        try {
            for (Map.Entry<String, JsonElement> animation : loadedAnimations.get("animations").getAsJsonObject().entrySet()) {
                registerAnimation(animation.getKey(), animation.getValue(), i);
                i--;
            }
        } finally {
            loadingOwnAnimations = false;
        }
    }
    /** True while registering the model's own animation file, whose JSON the loader keeps unchanged. */
    private boolean loadingOwnAnimations;

    @Override
    public void registerAnimation(String name, JsonElement animation, int priority) {
        JsonObject animObj = animation.getAsJsonObject();
        final JsonElement animationLength = animObj.get("animation_length");
        final double length = (animationLength == null || animationLength.isJsonNull()) ? 0 : animationLength.getAsDouble();
        if (!Double.isFinite(length) || length < 0) {
            throw new IllegalArgumentException("Animation length must be finite and nonnegative");
        }

        final LoopMode loopMode = parseLoopMode(animObj.get("loop"));
        final double startDelay = Math.max(0.0, readOptionalScalarOrMolang(animObj.get("start_delay"), 0.0));
        final double loopDelay = Math.max(0.0, readOptionalScalarOrMolang(animObj.get("loop_delay"), 0.0));
        final double blendWeight = Math.max(0.0, readOptionalScalarOrMolang(animObj.get("blend_weight"), 1.0));
        final boolean override = animObj.has("override") && animObj.get("override").isJsonPrimitive()
                && animObj.get("override").getAsJsonPrimitive().isBoolean()
                && animObj.get("override").getAsBoolean();
        final String animTimeUpdate = readOptionalString(animObj, "anim_time_update");

        final double startDelayTicks = startDelay * 20.0;
        final double loopDelayTicks = loopDelay * 20.0;

        // Insertion order: channels attach to their bones in this order, and identical models
        // must end up with identically ordered channels to share predicted curves.
        Set<BoneAnimation> animationSet = new LinkedHashSet<>();
        Set<String> animatedBones = new LinkedHashSet<>();
        Map<String, ModelAnimationClassic.VisibilityTrack> visibilityTracks = new LinkedHashMap<>();

        JsonElement bonesElement = animObj.get("bones");
        if (bonesElement != null && bonesElement.isJsonObject()) {
            for (Map.Entry<String, JsonElement> boneEntry : bonesElement.getAsJsonObject().entrySet()) {
                String boneName = boneEntry.getKey();
                var bone = model.getPart(boneName);
                if (bone == null || !boneEntry.getValue().isJsonObject()) continue;

                JsonObject boneObj = boneEntry.getValue().getAsJsonObject();
                JsonElement animationRotation = boneObj.get("rotation");
                JsonElement animationPosition = boneObj.get("position");
                JsonElement animationScale = boneObj.get("scale");
                JsonElement animationVisibility = boneObj.get("visibility");

                boolean animated = addChannel(animationSet, name, boneName, bone, animationRotation,
                        ModelLoader.AnimationType.ROTATION, length, loopMode, startDelayTicks, loopDelayTicks, animTimeUpdate);
                animated |= addChannel(animationSet, name, boneName, bone, animationPosition,
                        ModelLoader.AnimationType.TRANSLATION, length, loopMode, startDelayTicks, loopDelayTicks, animTimeUpdate);
                animated |= addChannel(animationSet, name, boneName, bone, animationScale,
                        ModelLoader.AnimationType.SCALE, length, loopMode, startDelayTicks, loopDelayTicks, animTimeUpdate);

                if (hasKeyframes(animationVisibility)) {
                    ModelAnimationClassic.VisibilityTrack track = parseVisibilityTrack(animationVisibility);
                    if (track != null) {
                        visibilityTracks.put(boneName, track);
                        animated = true;
                    }
                }

                if (animated) {
                    animatedBones.add(boneName);
                }
            }
        }

        // Parse Blockbench timeline markers
        List<AnimationMarker> markers = parseMarkers(animObj.get("markers"));

        // Parse Blockbench sound/particle/timeline effects for this animation
        List<AnimationEffect> effects = new ArrayList<>();
        JsonElement effectsJson = animObj.get("effects");
        if (effectsJson != null && effectsJson.isJsonArray()) {
            for (JsonElement el : effectsJson.getAsJsonArray()) {
                if (!el.isJsonObject()) continue;
                JsonObject o = el.getAsJsonObject();
                JsonElement timeEl = o.get("time");
                if (timeEl == null || timeEl.isJsonNull()) continue;
                double timeSec = timeEl.getAsDouble();
                if (!Double.isFinite(timeSec) || timeSec < 0) continue;
                String channel = readOptionalString(o, "channel");
                AnimationEffect.Type type = switch (channel == null ? "" : channel) {
                    case "sound" -> AnimationEffect.Type.SOUND;
                    case "particle" -> AnimationEffect.Type.PARTICLE;
                    default -> AnimationEffect.Type.TIMELINE;
                };
                int tick = (int) Math.round(timeSec * 20.0);
                effects.add(new AnimationEffect(name, type, tick,
                        readOptionalString(o, "effect"),
                        readOptionalString(o, "locator"),
                        readOptionalString(o, "script"),
                        readOptionalString(o, "file"),
                        readOptionalFloat(o, "volume", 1.0f),
                        readOptionalFloat(o, "pitch", 1.0f),
                        readOptionalString(o, "source")));
            }
            effects.sort(Comparator.comparingInt(AnimationEffect::tick));
        }
        int lengthTicks = length == 0 ? 0 : Math.max(1, (int) Math.round(length * 20.0));
        // Parse and compile everything before touching live playback or bone bindings.
        retireAnimation(name);
        for (BoneAnimation channel : animationSet) model.getPart(channel.boneName()).addAnimation(channel);
        animations.put(name, new ModelAnimationClassic(
                name, lengthTicks, priority, animationSet, animatedBones,
                loopMode, startDelay, loopDelay, blendWeight, override, animTimeUpdate, markers, visibilityTracks));
        if (!effects.isEmpty()) {
            effectsByAnimation.put(name, List.copyOf(effects));
        }
    }

    private static LoopMode parseLoopMode(@Nullable JsonElement loopElement) {
        if (loopElement == null || loopElement.isJsonNull() || !loopElement.isJsonPrimitive()) {
            return LoopMode.ONCE;
        }
        JsonPrimitive prim = loopElement.getAsJsonPrimitive();
        if (prim.isBoolean()) {
            return prim.getAsBoolean() ? LoopMode.LOOP : LoopMode.ONCE;
        }
        if (prim.isString()) {
            String raw = prim.getAsString().trim().toLowerCase(Locale.ROOT);
            return switch (raw) {
                case "hold", "hold_on_last_frame" -> LoopMode.HOLD;
                case "loop", "true" -> LoopMode.LOOP;
                default -> LoopMode.ONCE;
            };
        }
        return LoopMode.ONCE;
    }

    private double readOptionalScalarOrMolang(@Nullable JsonElement el, double fallback) {
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return fallback;
        JsonPrimitive prim = el.getAsJsonPrimitive();
        if (prim.isNumber()) {
            double v = prim.getAsDouble();
            return Double.isFinite(v) ? v : fallback;
        }
        if (prim.isString()) {
            String raw = prim.getAsString().trim();
            if (raw.isEmpty()) return fallback;
            try {
                double v = Double.parseDouble(raw);
                return Double.isFinite(v) ? v : fallback;
            } catch (NumberFormatException ignored) {
                MQLData data = new MQLData();
                data.setVariables(model.getMolangVariables());
                double v = MQLPoint.compileExpression(raw).evaluate(data);
                return Double.isFinite(v) ? v : fallback;
            }
        }
        return fallback;
    }

    private static List<AnimationMarker> parseMarkers(@Nullable JsonElement markersEl) {
        if (markersEl == null || !markersEl.isJsonArray()) return List.of();
        List<AnimationMarker> markers = new ArrayList<>();
        for (JsonElement el : markersEl.getAsJsonArray()) {
            if (!el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            JsonElement timeEl = o.get("time");
            if (timeEl == null || !timeEl.isJsonPrimitive() || !timeEl.getAsJsonPrimitive().isNumber()) continue;
            double time = timeEl.getAsDouble();
            if (!Double.isFinite(time) || time < 0) continue;
            String markerName = readOptionalString(o, "name");
            if (markerName == null) markerName = "";
            String color = readOptionalString(o, "color");
            markers.add(new AnimationMarker(markerName, time, color));
        }
        markers.sort(Comparator.comparingDouble(AnimationMarker::time));
        return markers.isEmpty() ? List.of() : List.copyOf(markers);
    }

    private static @Nullable ModelAnimationClassic.VisibilityTrack parseVisibilityTrack(JsonElement channel) {
        TreeMap<Double, ModelAnimationClassic.VisibilityPoint> map = new TreeMap<>();
        if (channel.isJsonObject()) {
            JsonObject obj = channel.getAsJsonObject();
            if (obj.has("post") || obj.has("pre") || obj.has("visibility")) {
                ModelAnimationClassic.VisibilityPoint pt = parseVisibilityPoint(obj);
                if (pt != null) map.put(0.0, pt);
            } else {
                for (var entry : obj.entrySet()) {
                    double t;
                    try {
                        t = Double.parseDouble(entry.getKey());
                    } catch (NumberFormatException ignored) {
                        continue;
                    }
                    if (!Double.isFinite(t) || t < 0) continue;
                    ModelAnimationClassic.VisibilityPoint pt = parseVisibilityPoint(entry.getValue());
                    if (pt != null) map.put(t == 0.0 ? 0.0 : t, pt);
                }
            }
        } else {
            ModelAnimationClassic.VisibilityPoint pt = parseVisibilityPoint(channel);
            if (pt != null) map.put(0.0, pt);
        }
        return map.isEmpty() ? null : new ModelAnimationClassic.VisibilityTrack(map);
    }

    private static @Nullable ModelAnimationClassic.VisibilityPoint parseVisibilityPoint(JsonElement el) {
        if (el == null || el.isJsonNull()) return null;
        if (el.isJsonObject()) {
            JsonObject obj = el.getAsJsonObject();
            JsonElement inner = obj.get("post");
            if (inner == null) inner = obj.get("visibility");
            if (inner == null) inner = obj.get("pre");
            if (inner == null) inner = obj.get("value");
            return parseVisibilityPoint(inner);
        }
        if (el.isJsonArray() && !el.getAsJsonArray().isEmpty()) {
            return parseVisibilityPoint(el.getAsJsonArray().get(0));
        }
        if (el.isJsonPrimitive()) {
            JsonPrimitive prim = el.getAsJsonPrimitive();
            if (prim.isBoolean()) return new ModelAnimationClassic.VisibilityPoint(prim.getAsBoolean(), null);
            if (prim.isNumber()) return new ModelAnimationClassic.VisibilityPoint(prim.getAsDouble() != 0.0, null);
            if (prim.isString()) {
                String raw = prim.getAsString().trim();
                if (raw.equalsIgnoreCase("true")) return new ModelAnimationClassic.VisibilityPoint(true, null);
                if (raw.equalsIgnoreCase("false")) return new ModelAnimationClassic.VisibilityPoint(false, null);
                if (raw.isEmpty()) return null;
                try {
                    return new ModelAnimationClassic.VisibilityPoint(Double.parseDouble(raw) != 0.0, null);
                } catch (NumberFormatException ignored) {
                    return new ModelAnimationClassic.VisibilityPoint(null, MQLPoint.compileExpression(raw));
                }
            }
        }
        return null;
    }

    private static @Nullable String readOptionalString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return (el != null && !el.isJsonNull() && el.isJsonPrimitive()) ? el.getAsString() : null;
    }

    private static float readOptionalFloat(JsonObject obj, String key, float fallback) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return fallback;
        try {
            float v = el.getAsFloat();
            return Float.isFinite(v) ? v : fallback;
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    /** Compile one channel without binding it; bones are bound only after the whole clip parses. */
    private boolean addChannel(Set<BoneAnimation> channels, String animation, String boneName, ModelBone bone,
                               JsonElement keyframes, ModelLoader.AnimationType type, double length,
                               LoopMode loopMode, double startDelayTicks, double loopDelayTicks, String animTimeUpdate) {
        if (!hasKeyframes(keyframes)) return false;
        channels.add(new BoneAnimationImpl(model.getId(), animation, boneName, bone, keyframes, type,
                length, loopMode, startDelayTicks, loopDelayTicks, animTimeUpdate, false, loadingOwnAnimations));
        return true;
    }

    private static boolean hasKeyframes(JsonElement channel) {
        return channel != null && !channel.isJsonNull()
                && (!channel.isJsonObject() || !channel.getAsJsonObject().isEmpty());
    }

    @Override
    public void setEffectHandler(AnimationEffectHandler handler) {
        this.effectHandler = handler;
    }

    @Override
    public void registerAnimation(ModelAnimation animator) {
        Objects.requireNonNull(animator);
        if (animations.get(animator.name()) == animator) return;
        retireAnimation(animator.name());
        animations.put(animator.name(), animator);
    }

    /** Replacement cancels old playback and its completion callback; the new clip starts stopped. */
    private void retireAnimation(String name) {
        // Also detach any layers sourced from this animation name.
        if (!layers.isEmpty()) {
            List<String> toRemove = new ArrayList<>();
            for (ActiveLayer layer : layers.values()) {
                if (name.equals(layer.sourceAnimation)) toRemove.add(layer.layerId);
            }
            for (String lid : toRemove) detachAndRemoveLayer(lid);
        }

        ModelAnimation old = animations.get(name);
        if (old == null) return;
        if (fadingOnce == old) fadingOnce = null;
        old.stop();
        repeating.remove(name);
        if (activeRepeating == old) {
            activeRepeating = highestPriorityRepeating();
            if (activeRepeating != null && playingOnce == null) {
                activeRepeating.setWeight(1);
                activeRepeating.play(true);
            }
        }
        boolean interruptedOnce = name.equals(playingOnce);
        if (interruptedOnce) {
            playingOnce = null;
            holdingOnce = null;
            playingOnceBlendTicks = 0;
            playingOnceFadeOutStarted = false;
        }
        callbacks.remove(name);
        callbackTimers.remove(name);
        lastEffectTick.remove(name);
        effectsByAnimation.remove(name);
        detachChannels(old);
        if (interruptedOnce && activeRepeating != null) {
            activeRepeating.setWeight(1);
            activeRepeating.play(true);
        }
    }

    private void detachChannels(ModelAnimation animation) {
        if (!(animation instanceof ModelAnimationClassic classic)) return;
        for (var channel : classic.channels()) {
            ModelBone bone = model.getPart(channel.boneName());
            if (bone != null) bone.removeAnimation(channel);
        }
    }

    private void dropFadingOnce() {
        ModelAnimation fading = fadingOnce;
        fadingOnce = null;
        if (fading == null || fading.name().equals(playingOnce) || repeating.containsKey(fading.name())) return;
        fading.stop();
        lastEffectTick.remove(fading.name());
    }

    private @Nullable ModelAnimation highestPriorityRepeating() {
        ModelAnimation best = null;
        for (ModelAnimation candidate : repeating.values()) {
            if (best == null || candidate.priority() < best.priority()) {
                best = candidate;
            }
        }
        return best;
    }

    private boolean isAtFullWeight(ModelAnimation anim) {
        if (anim instanceof ModelAnimationClassic classic) return classic.isFullWeight();
        return anim.weight() >= 0.999;
    }

    @Override
    public void playRepeat(String animation) throws IllegalArgumentException {
        playRepeat(animation, AnimationDirection.FORWARD);
    }

    @Override
    public void playRepeat(String animation, int blendTicks) throws IllegalArgumentException {
        playRepeat(animation, AnimationDirection.FORWARD, blendTicks);
    }

    @Override
    public void playRepeat(String animation, AnimationDirection direction, int blendTicks) throws IllegalArgumentException {
        if (blendTicks <= 0) {
            playRepeat(animation, direction);
            return;
        }
        ModelAnimation modelAnimation = this.animations.get(animation);
        if (modelAnimation == null) throw new IllegalArgumentException("Animation " + animation + " does not exist");

        // Replacing a held one-shot transitions cleanly into the new repeat.
        if (holdingOnce != null) {
            ModelAnimation held = this.animations.get(holdingOnce);
            if (held != null && held != modelAnimation) {
                if (fadingOnce != null) dropFadingOnce();
                fadingOnce = held;
                held.blendTo(0, blendTicks);
            }
            playingOnce = null;
            holdingOnce = null;
            playingOnceBlendTicks = 0;
            playingOnceFadeOutStarted = false;
        }

        ModelAnimation existing = this.activeRepeating;
        if (existing == modelAnimation && modelAnimation.direction() == direction && isAtFullWeight(modelAnimation)) return;

        // A blended one-shot owns the weights until it has faded out: the new repeat only
        // becomes the clip it fades back into. Once that fade has started, join it, so the
        // three weights still add up to one.
        int fade = blendTicks;
        boolean join = false;
        if (playingOnce != null && playingOnceBlendTicks > 0) {
            double left = callbackTimers.getOrDefault(playingOnce, 0.0);
            join = left < playingOnceBlendTicks;
            if (!join) {
                modelAnimation.setDirection(direction);
                this.repeating.put(animation, modelAnimation);
                this.activeRepeating = modelAnimation;
                return;
            }
            fade = Math.max(1, (int) Math.ceil(left));
        }

        // fade out whatever is currently repeating (except the target)
        for (ModelAnimation other : this.repeating.values()) {
            if (other != modelAnimation) other.blendTo(0, fade);
        }

        modelAnimation.setDirection(direction);
        this.repeating.put(animation, modelAnimation);
        this.activeRepeating = modelAnimation;
        if (playingOnce == null || join) {
            // A clip that is still fading out keeps its weight and time: every clip then moves
            // linearly to its target over the same ticks, so the weights keep adding up to one.
            if (!modelAnimation.isPlaying()) {
                modelAnimation.setWeight(0);
                modelAnimation.play(false);
                lastEffectTick.remove(animation);
            }
            modelAnimation.blendTo(1, fade); // fade in
        }
    }

    @Override
    public void playRepeat(String animation, AnimationDirection direction) throws IllegalArgumentException {
        ModelAnimation modelAnimation = this.animations.get(animation);
        if (modelAnimation == null)
            throw new IllegalArgumentException("Animation " + animation + " does not exist");

        // Replacing a held one-shot stops it immediately.
        if (holdingOnce != null) {
            ModelAnimation held = this.animations.get(holdingOnce);
            if (held != null && held != modelAnimation) {
                held.stop();
                lastEffectTick.remove(holdingOnce);
            }
            playingOnce = null;
            holdingOnce = null;
            playingOnceBlendTicks = 0;
            playingOnceFadeOutStarted = false;
        }

        if (this.activeRepeating == modelAnimation && modelAnimation.direction() == direction && isAtFullWeight(modelAnimation)) return;

        // A blended one-shot owns the weights until it has faded out. Cutting the repeats
        // here would take their share of the pose away, so only the clip it returns to changes.
        if (playingOnce != null && playingOnceBlendTicks > 0) {
            playRepeat(animation, direction, 1);
            return;
        }

        modelAnimation.setDirection(direction);

        this.repeating.put(animation, modelAnimation);
        this.activeRepeating = modelAnimation;
        this.repeating.values().forEach(v -> {
            if (v != modelAnimation) {
                v.stop();
                lastEffectTick.remove(v.name());
            }
        });
        if (playingOnce == null) {
            modelAnimation.setWeight(1);
            modelAnimation.play(false);
            lastEffectTick.remove(animation);
        }
    }

    @Override
    public void stopRepeat(String animation) throws IllegalArgumentException {
        ModelAnimation modelAnimation = this.animations.get(animation);
        if (modelAnimation == null)
            throw new IllegalArgumentException("Animation " + animation + " does not exist");

        modelAnimation.stop();
        lastEffectTick.remove(animation);
        this.repeating.remove(animation);
        if (activeRepeating == modelAnimation) {
            activeRepeating = highestPriorityRepeating();
            if (activeRepeating != null && playingOnce == null) {
                activeRepeating.setDirection(AnimationDirection.FORWARD);
                activeRepeating.setWeight(1);
                activeRepeating.play(true);
            }
        }
    }

    @Override
    public void playOnce(String animation, Runnable cb) throws IllegalArgumentException {
        this.playOnce(animation, true, cb);
    }

    @Override
    public void playOnce(String animation, int blendTicks, Runnable cb) throws IllegalArgumentException {
        if (blendTicks <= 0) {
            playOnce(animation, cb);
            return;
        }
        playOnceInternal(animation, AnimationDirection.FORWARD, true, blendTicks, cb);
    }

    @Override
    public void playOnce(String animation, boolean override, Runnable cb) throws IllegalArgumentException {
        this.playOnce(animation, AnimationDirection.FORWARD, override, cb);
    }

    @Override
    public void playOnce(String animation, AnimationDirection direction, boolean override, Runnable cb) throws IllegalArgumentException {
        playOnceInternal(animation, direction, override, 0, cb);
    }

    private void playOnceInternal(String animation, AnimationDirection direction, boolean override,
                                  int blendTicks, Runnable cb) throws IllegalArgumentException {
        ModelAnimation modelAnimation = this.animations.get(animation);
        if (modelAnimation == null)
            throw new IllegalArgumentException("Animation " + animation + " does not exist");

        Runnable safeCb = cb != null ? cb : NO_OP;
        double callbackTimer = this.callbackTimers.getOrDefault(animation, 0.0);

        if (direction == AnimationDirection.PAUSE) {
            if (animation.equals(this.playingOnce) && callbackTimer > 0) {
                modelAnimation.setDirection(AnimationDirection.PAUSE);
                Runnable previous = this.callbacks.put(animation, safeCb);
                if (previous != null) previous.run();
            }
            return;
        }

        AnimationDirection currentDirection = modelAnimation.direction();
        modelAnimation.setDirection(direction);

        Runnable previousSame = this.callbacks.remove(animation);
        if (previousSame != null) {
            previousSame.run();
        }

        if (animation.equals(this.playingOnce) && holdingOnce == null && currentDirection != direction) {
            // This animation was already playing, but in a different direction
            this.callbacks.put(animation, safeCb);
            if (currentDirection != AnimationDirection.PAUSE)
                this.callbackTimers.put(animation, modelAnimation.animationTime() - callbackTimer + 1.0);
        } else { // This animation was not playing, was holding, or was in the same direction
            this.holdingOnce = null;
            this.playingOnceFadeOutStarted = false;
            int blend = Math.min(blendTicks, Math.max(0, modelAnimation.animationTime() / 3));
            boolean crossfade = blend > 0 && override;
            // What the model shows right now carries on into the blend: the weight of everything
            // that fades out while this clip fades in. Without it the pose would lose weight
            // (and the model would shrink towards its rest pose) for the length of the blend.
            double carried = 0;
            if (crossfade) {
                for (ModelAnimation shown : baseRenderAnimations()) if (shown != modelAnimation) carried += shown.weight();
                carried = Math.max(0, Math.min(1, carried));
            }
            if (fadingOnce != null && (!crossfade || fadingOnce == modelAnimation)) dropFadingOnce();
            if (playingOnce != null) { // Stop current animation and clear its stale timer/callback
                String oldOnce = playingOnce;
                ModelAnimation oldAnim = this.animations.get(oldOnce);
                boolean keep = crossfade && oldAnim != null && oldAnim != modelAnimation
                        && oldAnim.isPlaying() && !oldAnim.fadedOut() && !repeating.containsKey(oldOnce);
                if (keep) {
                    // The clip being replaced fades out under the new one. Two outgoing
                    // one-shots are not tracked: an older one still fading is cut here.
                    if (fadingOnce != null && fadingOnce != oldAnim) {
                        carried = Math.max(0, carried - fadingOnce.weight());
                        dropFadingOnce();
                    }
                    fadingOnce = oldAnim;
                    oldAnim.blendTo(0, blend);
                } else if (oldAnim != null) {
                    oldAnim.stop();
                }
                if (!oldOnce.equals(animation)) {
                    this.callbackTimers.remove(oldOnce);
                    this.callbacks.remove(oldOnce);
                    this.lastEffectTick.remove(oldOnce);
                }
                modelAnimation.stop();
            }
            // Everything outgoing ends on the same tick as the fade-in.
            if (fadingOnce != null) fadingOnce.blendTo(0, blend);
            playingOnce = animation;
            playingOnceStopRequested = false;
            playingOnceBlendTicks = blend;
            playingOnceOverride = override;

            double totalTicks = modelAnimation.animationTime() + modelAnimation.startDelaySeconds() * 20.0;
            this.callbacks.put(animation, safeCb);
            this.callbackTimers.put(animation, totalTicks);
            this.lastEffectTick.remove(animation);
            if (playingOnceBlendTicks > 0) {
                modelAnimation.setWeight(override ? 1 - carried : 0);
                modelAnimation.play(false);
                modelAnimation.blendTo(1, playingOnceBlendTicks);
            } else {
                modelAnimation.setWeight(1);
                modelAnimation.play(false);
            }

            Set<String> animatedBones = modelAnimation.getAnimatedBones();
            this.repeating.values().forEach(v -> {
                if (!v.name().equals(animation)) {
                    if (playingOnceBlendTicks > 0 && override) {
                        v.blendTo(0, playingOnceBlendTicks);
                    } else if (override) {
                        v.stop(); //Stop all repeating animations
                    } else {
                        v.stop(animatedBones); //Stop all 'animatedBones' for all repeating animations
                    }
                }
            });
        }
    }

    @Override
    public boolean stopOnce(int blendTicks) {
        String name = playingOnce;
        ModelAnimation once = name == null ? null : animations.get(name);
        if (once == null) return false;

        // Stopping a held one-shot releases the hold cleanly (with optional fade-out).
        if (name.equals(holdingOnce)) {
            holdingOnce = null;
            int fade = playingOnceOverride ? Math.max(0, blendTicks) : 0;
            if (fade <= 0) {
                once.stop();
                lastEffectTick.remove(name);
                playingOnce = null;
                playingOnceBlendTicks = 0;
                playingOnceFadeOutStarted = false;
                if (activeRepeating != null) {
                    this.repeating.putIfAbsent(activeRepeating.name(), activeRepeating);
                    activeRepeating.setWeight(1);
                    activeRepeating.play(true);
                }
                return true;
            }
            playingOnceBlendTicks = fade;
            playingOnceFadeOutStarted = false;
            callbacks.put(name, NO_OP);
            callbackTimers.put(name, (double) fade);
            return true;
        }

        double left = callbackTimers.getOrDefault(name, 0.0);
        if (once.direction() == AnimationDirection.PAUSE) {
            // A paused one-shot does not count down; let it run so that it can end.
            once.setDirection(AnimationDirection.FORWARD);
        }
        if (playingOnceBlendTicks > 0 && left < playingOnceBlendTicks) return true; // already fading out
        int fade = playingOnceOverride ? Math.max(0, Math.min(blendTicks, (int) Math.floor(left))) : 0;
        // The next tick sees the clip at the start of its final fade (or at its end) and takes
        // the same path as a clip that got there by itself, completion callback included.
        playingOnceBlendTicks = fade;
        playingOnceFadeOutStarted = false;
        playingOnceStopRequested = true;
        callbackTimers.put(name, (double) fade);
        return true;
    }

    // ---- Concurrent Multi-Layer Animation Stack ----

    @Override
    public void playLayer(String layerId, String animation, LayerOptions options) throws IllegalArgumentException {
        if (layerId == null || layerId.isBlank()) {
            throw new IllegalArgumentException("Layer id must not be null or blank");
        }
        Objects.requireNonNull(options, "LayerOptions must not be null");
        ModelAnimation raw = this.animations.get(animation);
        if (raw == null) {
            throw new IllegalArgumentException("Animation " + animation + " does not exist");
        }
        if (!(raw instanceof ModelAnimationClassic template)) {
            throw new IllegalArgumentException("Animation " + animation + " does not support multi-layer playback");
        }

        detachAndRemoveLayer(layerId);

        int effectivePriority = options.priority() * 10000 + (nextLayerSequence++);
        String layerClipName = "layer:" + layerId + ":" + animation;
        ModelAnimationClassic instance = template.createLayerInstance(model, layerClipName, options, effectivePriority);

        for (BoneAnimation channel : instance.channels()) {
            ModelBone bone = model.getPart(channel.boneName());
            if (bone != null) {
                bone.addAnimation(channel);
                layerAnimationByChannel.put(channel, instance);
            }
        }

        instance.setDirection(AnimationDirection.FORWARD);
        if (options.transitionTicks() > 0) {
            instance.setWeight(0.0);
            instance.play(false);
            instance.blendTo(options.weight(), options.transitionTicks());
        } else {
            instance.setWeight(options.weight());
            instance.play(false);
        }

        double remaining = (instance.loopMode() == LoopMode.ONCE && instance.animationTime() > 0)
                ? (instance.animationTime() + instance.startDelaySeconds() * 20.0)
                : Double.POSITIVE_INFINITY;

        layers.put(layerId, new ActiveLayer(layerId, animation, instance, options, effectivePriority, remaining));
        applyBoneVisibility();
    }

    @Override
    public void stopLayer(String layerId, int transitionTicks) {
        if (layerId == null) return;
        ActiveLayer layer = layers.get(layerId);
        if (layer == null) return;
        if (transitionTicks <= 0) {
            detachAndRemoveLayer(layerId);
            applyBoneVisibility();
        } else {
            layer.stopping = true;
            layer.instance.blendTo(0.0, transitionTicks);
        }
    }

    @Override
    public void setLayerWeight(String layerId, double weight, int transitionTicks) {
        if (!Double.isFinite(weight) || weight < 0.0) {
            throw new IllegalArgumentException("Layer weight must be finite and nonnegative: " + weight);
        }
        if (layerId == null) return;
        ActiveLayer layer = layers.get(layerId);
        if (layer == null) return;
        layer.stopping = false;
        if (transitionTicks <= 0) {
            layer.instance.setWeight(weight);
        } else {
            layer.instance.blendTo(weight, transitionTicks);
        }
    }

    @Override
    public boolean isLayerPlaying(String layerId) {
        if (layerId == null) return false;
        ActiveLayer layer = layers.get(layerId);
        return layer != null && layer.instance.isPlaying() && !layer.instance.fadedOut();
    }

    @Override
    public Set<String> getActiveLayers() {
        return layers.isEmpty() ? Set.of() : Set.copyOf(layers.keySet());
    }

    private void detachAndRemoveLayer(String layerId) {
        ActiveLayer old = layers.remove(layerId);
        if (old == null) return;
        old.instance.stop();
        for (BoneAnimation channel : old.instance.channels()) {
            layerAnimationByChannel.remove(channel);
            ModelBone bone = model.getPart(channel.boneName());
            if (bone != null) bone.removeAnimation(channel);
        }
    }

    /** Look up the owning {@link ModelAnimation} for a channel (base clip or concurrent layer). */
    @org.jetbrains.annotations.ApiStatus.Internal
    public @Nullable ModelAnimation animationForChannel(BoneAnimation channel) {
        if (channel == null) return null;
        ModelAnimation layerAnim = layerAnimationByChannel.isEmpty() ? null : layerAnimationByChannel.get(channel);
        if (layerAnim != null) return layerAnim;
        return animations.get(channel.name());
    }

    private List<ModelAnimation> baseRenderAnimations() {
        ModelAnimation once = playingOnce != null ? animations.get(playingOnce) : null;
        boolean onceActive = once != null && once.isPlaying() && !once.fadedOut();
        int repeatCount = repeating.size();
        ModelAnimation fading = fadingOnce;
        boolean fadingActive = fading != null && fading != once && fading.isPlaying() && !fading.fadedOut()
                && !repeating.containsKey(fading.name());
        if (fadingActive) {
            List<ModelAnimation> result = new ArrayList<>(repeatCount + 2);
            for (ModelAnimation animation : repeating.values()) {
                if (animation != null && animation.isPlaying() && !animation.fadedOut()) result.add(animation);
            }
            result.add(fading);
            if (onceActive && !repeating.containsKey(playingOnce)) result.add(once);
            return result;
        }
        if (repeatCount == 0) {
            return onceActive ? List.of(once) : List.of();
        }
        if (repeatCount == 1 && !onceActive) {
            ModelAnimation single = repeating.values().iterator().next();
            return (single != null && single.isPlaying() && !single.fadedOut()) ? List.of(single) : List.of();
        }
        List<ModelAnimation> result = new ArrayList<>(repeatCount + (onceActive ? 1 : 0));
        for (ModelAnimation animation : repeating.values()) {
            if (animation != null && animation.isPlaying() && !animation.fadedOut()) {
                result.add(animation);
            }
        }
        if (onceActive && !repeating.containsKey(playingOnce)) {
            result.add(once);
        }
        return result;
    }

    /** Animations that currently contribute to the rendered pose, including outgoing blends and active layers. */
    public List<ModelAnimation> renderAnimations() {
        List<ModelAnimation> base = baseRenderAnimations();
        if (layers.isEmpty()) return base;
        List<ModelAnimation> combined = new ArrayList<>(base.size() + layers.size());
        combined.addAll(base);
        for (ActiveLayer layer : layers.values()) {
            if (layer.instance.isPlaying() && !layer.instance.fadedOut()) {
                combined.add(layer.instance);
            }
        }
        return combined;
    }

    private void scheduledTick() {
        if (destroyed) return;
        boolean runNow = false;
        synchronized (schedulerLock) {
            if (destroyed) return;
            if (model instanceof GenericModelImpl standard && standard.animationTickAtEnd()) {
                // Defer the complete update, including clock advancement. Redrawing after the
                // ordinary update would sample the next phase against this tick's world clock.
                endTickRequested = true;
                SideBySide.add(standard.getRenderDriver());
                // Reuse the task: allocating a fresh scheduled task per model per tick adds
                // avoidable garbage in crowds. Only phase changes create/cancel this task.
                if (pendingTick == null) pendingTick = MinecraftServer.getSchedulerManager().scheduleTask(() -> {
                    boolean shouldRun;
                    synchronized (schedulerLock) {
                        shouldRun = endTickRequested && !destroyed;
                        endTickRequested = false;
                    }
                    if (shouldRun) { SideBySide.run(); tick(); }
                }, TaskSchedule.immediate(), TaskSchedule.tick(1), ExecutionType.TICK_END);
            } else {
                endTickRequested = false;
                if (pendingTick != null) { pendingTick.cancel(); pendingTick = null; }
                runNow = true;
            }
        }
        if (runNow) tick();
    }

    private void tick() {
        try {
            boolean finishedAny = false;
            if (!callbackTimers.isEmpty()) {
                List<Map.Entry<String, Double>> timerSnapshot = List.copyOf(callbackTimers.entrySet());
                for (Map.Entry<String, Double> entry : timerSnapshot) {
                    String animName = entry.getKey();
                    var modelAnimation = animations.get(animName); // Get playOnce animation from string
                    if (modelAnimation == null) {
                        callbackTimers.remove(animName);
                        callbacks.remove(animName);
                        continue;
                    }

                    double remaining = entry.getValue();
                    if (remaining <= 1e-9) { // All ticks were removed so playOnce should end (or enter hold)
                        AnimationEffectHandler endHandler = this.effectHandler;
                        if (endHandler != null && !effectsByAnimation.isEmpty() && modelAnimation.isPlaying()) {
                            ca.atlasengine.multipart.model_bones.ModelBoneImpl.beginDrawFrame();
                            fireEffectsFor(modelAnimation, endHandler);
                        }
                        AnimationDirection finishedDir = modelAnimation.direction();
                        boolean shouldHold = modelAnimation.loopMode() == LoopMode.HOLD
                                && playingOnceBlendTicks <= 0
                                && !playingOnceStopRequested
                                && animName.equals(this.playingOnce);

                        if (shouldHold) {
                            // Hold on final frame indefinitely until stopped or replaced.
                            this.holdingOnce = animName;
                            callbackTimers.remove(animName);
                            var cb = callbacks.remove(animName);
                            finishedAny = true;
                            this.model.triggerAnimationEnd(animName, finishedDir);
                            if (cb != null) cb.run();
                            continue;
                        }

                        if (this.playingOnce != null && this.playingOnce.equals(animName)) {
                            if (fadingOnce != null) dropFadingOnce();
                            ModelAnimation repeat = this.activeRepeating;
                            // After a blend the repeat is normally already playing. It is not
                            // when it was changed without a blend while the one-shot faded out.
                            if (repeat != null && (playingOnceBlendTicks <= 0 || !repeat.isPlaying())) {
                                this.repeating.putIfAbsent(repeat.name(), repeat);
                                // A cut, not a fade: nothing else may keep a share of the pose.
                                for (ModelAnimation other : this.repeating.values()) {
                                    if (other != repeat && other != modelAnimation && other.isPlaying()) {
                                        other.stop();
                                        lastEffectTick.remove(other.name());
                                    }
                                }
                                repeat.setWeight(1);
                                repeat.play(true);
                            }
                            this.playingOnce = null;
                            this.holdingOnce = null;
                            this.playingOnceBlendTicks = 0;
                            this.playingOnceFadeOutStarted = false;
                        }

                        modelAnimation.stop();
                        callbackTimers.remove(animName);
                        lastEffectTick.remove(animName);
                        var cb = callbacks.remove(animName);
                        finishedAny = true;

                        // Fire event and callback AFTER cleaning up playback state so listeners
                        // restarting the same animation are not immediately cancelled.
                        this.model.triggerAnimationEnd(animName, finishedDir);
                        if (cb != null) cb.run();
                    } else {
                        if (modelAnimation.direction() != AnimationDirection.PAUSE) {
                            if (playingOnceBlendTicks > 0 && !playingOnceFadeOutStarted
                                    && remaining <= playingOnceBlendTicks + 1e-9 && animName.equals(this.playingOnce)) {
                                playingOnceFadeOutStarted = true;
                                int fadeTicks = Math.max(1, (int) Math.ceil(remaining));
                                modelAnimation.blendTo(0, fadeTicks);
                                ModelAnimation repeat = this.activeRepeating;
                                // Everything else fades over the same ticks, so the weights keep
                                // adding up to one even when the one-shot is stopped while it is
                                // still fading in, or the repeat changed meanwhile.
                                for (ModelAnimation other : this.repeating.values()) {
                                    if (other != repeat && other != modelAnimation) other.blendTo(0, fadeTicks);
                                }
                                if (fadingOnce != null) fadingOnce.blendTo(0, fadeTicks);
                                if (repeat != null) {
                                    this.repeating.putIfAbsent(repeat.name(), repeat);
                                    if (!repeat.isPlaying()) repeat.setWeight(0);
                                    repeat.play(true);
                                    repeat.blendTo(1, fadeTicks);
                                }
                            }
                            double step = modelAnimation.getSpeed();
                            if (step > 0.0) {
                                callbackTimers.put(animName, remaining - step);
                            }
                        }
                    }
                }
            }

            if (callbacks.isEmpty() && repeating.isEmpty() && layers.isEmpty() && holdingOnce == null) {
                applyBoneVisibility();
                if (finishedAny || (model instanceof GenericModelImpl standard && standard.hasRenderDriver())) {
                    this.model.draw();
                }
                return;
            }

            // Apply bone visibility keyframes BEFORE drawing so CPU and GPU observe the same visibility on this tick.
            applyBoneVisibility();

            // A failed draw must not stop the animation clocks: the same state would fail again
            // on every later tick and the model would stay frozen.
            try {
                this.model.draw();
            } catch (RuntimeException drawFailure) {
                reportTickError(drawFailure);
            }

            fireEffects();

            // Advance only active repeating / one-shot / layer animations instead of scanning all idle clips.
            for (ModelAnimation animation : this.repeating.values()) {
                if (animation.isPlaying()) animation.tick();
            }
            if (playingOnce != null && !this.repeating.containsKey(playingOnce)) {
                ModelAnimation once = this.animations.get(playingOnce);
                if (once != null && once.isPlaying()) once.tick();
            }
            if (fadingOnce != null) {
                ModelAnimation fading = fadingOnce;
                boolean current = fading.name().equals(playingOnce) || repeating.containsKey(fading.name());
                if (current) fadingOnce = null;
                else if (!fading.isPlaying() || fading.fadedOut()) dropFadingOnce();
                else {
                    fading.tick();
                    if (fading.fadedOut()) dropFadingOnce();
                }
            }

            // Advance active concurrent layers and prune finished ONCE or faded-out stopping layers.
            if (!layers.isEmpty()) {
                List<String> layersToDetach = null;
                for (ActiveLayer layer : List.copyOf(layers.values())) {
                    if (layer.instance.isPlaying()) {
                        layer.instance.tick();
                    }
                    if (Double.isFinite(layer.remainingTicks) && layer.instance.direction() != AnimationDirection.PAUSE) {
                        layer.remainingTicks -= layer.instance.getSpeed();
                        if (layer.remainingTicks <= 1e-9) {
                            if (layersToDetach == null) layersToDetach = new ArrayList<>();
                            layersToDetach.add(layer.layerId);
                            continue;
                        }
                    }
                    if (layer.stopping && layer.instance.fadedOut()) {
                        if (layersToDetach == null) layersToDetach = new ArrayList<>();
                        layersToDetach.add(layer.layerId);
                    }
                }
                if (layersToDetach != null) {
                    for (String lid : layersToDetach) detachAndRemoveLayer(lid);
                }
            }

            // Drop repeating animations that have finished blending out.
            if (!this.repeating.isEmpty() && (playingOnce == null || playingOnceBlendTicks <= 0)) {
                for (var it = this.repeating.entrySet().iterator(); it.hasNext(); ) {
                    var entry = it.next();
                    // The clip a one-shot returns to stays registered while it waits at weight 0.
                    if (entry.getValue().fadedOut() && !(playingOnce != null && entry.getValue() == activeRepeating)) {
                        entry.getValue().stop();
                        lastEffectTick.remove(entry.getKey());
                        it.remove();
                    }
                }
            }
        } catch (Exception e) {
            reportTickError(e);
        }
    }

    /** Evaluates bone visibility keyframes across active animations and restores released bones. */
    private void applyBoneVisibility() {
        Map<String, Boolean> desired = null;
        Map<String, Double> vars = null;

        for (ModelAnimation anim : repeating.values()) {
            if (anim instanceof ModelAnimationClassic classic && classic.hasVisibilityTracks()
                    && classic.isPlaying() && !classic.fadedOut()) {
                if (desired == null) { desired = new LinkedHashMap<>(); vars = model.getMolangVariables(); }
                evaluateVisibilityTracks(classic, vars, desired);
            }
        }
        if (playingOnce != null) {
            ModelAnimation once = animations.get(playingOnce);
            if (once instanceof ModelAnimationClassic classic && classic.hasVisibilityTracks()
                    && classic.isPlaying() && !classic.fadedOut()) {
                if (desired == null) { desired = new LinkedHashMap<>(); vars = model.getMolangVariables(); }
                evaluateVisibilityTracks(classic, vars, desired);
            }
        }
        if (!layers.isEmpty()) {
            List<ActiveLayer> sortedLayers = new ArrayList<>(layers.values());
            if (sortedLayers.size() > 1) {
                sortedLayers.sort(Comparator.comparingInt(l -> l.effectivePriority));
            }
            for (ActiveLayer layer : sortedLayers) {
                if (layer.instance.hasVisibilityTracks() && layer.instance.isPlaying() && !layer.instance.fadedOut()) {
                    if (desired == null) { desired = new LinkedHashMap<>(); vars = model.getMolangVariables(); }
                    evaluateVisibilityTracks(layer.instance, vars, desired);
                }
            }
        }

        if (desired == null && visibilityOriginalState.isEmpty()) return;

        if (desired != null) {
            for (var entry : desired.entrySet()) {
                String boneName = entry.getKey();
                boolean visible = entry.getValue();
                visibilityOriginalState.putIfAbsent(boneName, model.isBoneVisible(boneName));
                if (model.isBoneVisible(boneName) != visible) {
                    model.setBoneVisible(boneName, visible);
                }
            }
        }

        if (!visibilityOriginalState.isEmpty()) {
            for (var it = visibilityOriginalState.entrySet().iterator(); it.hasNext(); ) {
                var entry = it.next();
                if (desired == null || !desired.containsKey(entry.getKey())) {
                    model.setBoneVisible(entry.getKey(), entry.getValue());
                    it.remove();
                }
            }
        }
    }

    private static void evaluateVisibilityTracks(ModelAnimationClassic anim, Map<String, Double> vars, Map<String, Boolean> out) {
        double timeSec = anim.currentTimeSeconds();
        for (var entry : anim.visibilityTracks().entrySet()) {
            out.put(entry.getKey(), entry.getValue().evaluate(timeSec, vars));
        }
    }

    private String lastTickError;
    private int repeatedTickErrors;
    /** A persistent failure repeats every tick: log it once, then a count once a minute. */
    private void reportTickError(Exception e) {
        String error = String.valueOf(e);
        if (!error.equals(lastTickError)) {
            lastTickError = error;
            repeatedTickErrors = 0;
            LOGGER.log(Level.ERROR, "Error ticking animation handler for model " + model.getId(), e);
        } else if (++repeatedTickErrors % 1200 == 0) {
            LOGGER.log(Level.ERROR, "Error ticking animation handler for model " + model.getId()
                    + " repeated " + repeatedTickErrors + " times: " + error);
        }
    }

    /** Fire any sound/particle/timeline effects the currently-playing animations crossed this tick. */
    private void fireEffects() {
        AnimationEffectHandler handler = this.effectHandler;
        if (handler == null || effectsByAnimation.isEmpty()) return;

        for (ModelAnimation anim : repeating.values()) {
            // One that fades out has been replaced: a foot it would still put down is not heard.
            if (anim == activeRepeating) fireEffectsFor(anim, handler);
            else lastEffectTick.remove(anim.name());
        }
        if (playingOnce != null && !repeating.containsKey(playingOnce)) {
            ModelAnimation once = animations.get(playingOnce);
            if (once != null) fireEffectsFor(once, handler);
        }
    }

    private void fireEffectsFor(ModelAnimation anim, AnimationEffectHandler handler) {
        List<AnimationEffect> effects = effectsByAnimation.get(anim.name());
        if (effects == null || effects.isEmpty()) return;

        if (!anim.isPlaying()) {
            lastEffectTick.remove(anim.name());
            return;
        }
        int cur = anim.currentTick();
        // Under a blended one-shot a repeat plays on at weight 0. Nothing of it is seen, so nothing of it is heard.
        if (anim.fadedOut()) {
            lastEffectTick.put(anim.name(), cur);
            return;
        }
        Integer lastBoxed = lastEffectTick.get(anim.name());
        if (lastBoxed != null && lastBoxed == cur) return;

        boolean backward = anim.direction() == AnimationDirection.BACKWARD;
        for (AnimationEffect effect : effects) {
            int t = effect.tick();
            boolean crossed;
            if (lastBoxed == null) {
                crossed = (t == cur);
            } else {
                int last = lastBoxed;
                if (backward) {
                    crossed = (last > cur) ? (t < last && t >= cur) : (t < last || t >= cur);
                } else {
                    crossed = (last < cur) ? (t > last && t <= cur) : (t > last || t <= cur);
                }
            }
            if (crossed) {
                try {
                    handler.onEffect(model, effect);
                } catch (Exception e) {
                    LOGGER.log(Level.ERROR, "Error firing animation effect " + effect.effect() + " on model " + model.getId(), e);
                }
            }
        }
        lastEffectTick.put(anim.name(), cur);
    }

    /** Built-in effect handler (see {@link AnimationHandler#DEFAULT_EFFECT_HANDLER}). */
    public static void playDefaultEffect(GenericModel model, AnimationEffect effect) {
        int visualLag = model.getVisualLagTicks();
        switch (effect.type()) {
            case SOUND -> {
                Key key = resolveSoundKey(effect);
                if (key == null) return;
                Point pos = effectPosition(model, effect);
                if (pos == null) return;
                Sound.Source source = parseSoundSource(effect.soundSource());
                float volume = Float.isFinite(effect.volume()) ? Math.max(0f, effect.volume()) : 1f;
                float pitch = Float.isFinite(effect.pitch()) ? Math.max(0.01f, effect.pitch()) : 1f;
                Sound sound = Sound.sound(key, source, volume, pitch);
                Runnable play = () -> {
                    if (!model.isDestroyed()) {
                        model.getViewers().forEach(viewer -> viewer.playSound(sound, pos.x(), pos.y(), pos.z()));
                    }
                };
                runWithVisualLag(visualLag, play);
            }
            case PARTICLE -> {
                // If optional ParticleEmitter is on the classpath and has a matching Snowstorm effect, play it.
                // Delay start by max(0, visualLag - 1) so TextDisplay's 1-tick client interpolation lands
                // cleanly on the exact visual GPU frame.
                if (visualLag > 1 && MinecraftServer.process() != null && ParticleEmitterSupport.isAvailable()) {
                    Point fallbackPos = effectPosition(model, effect);
                    if (model instanceof GenericModelImpl standard) standard.expectVisualLocator(effect.locator());
                    runWithVisualLag(visualLag - 1, () -> {
                        if (model.isDestroyed()) return;
                        if (ParticleEmitterSupport.tryPlay(model, effect)) return;
                        playVanillaParticleDelayed(model, effect, fallbackPos, 1);
                    });
                    return;
                }
                if (ParticleEmitterSupport.tryPlay(model, effect)) return;

                Point pos = effectPosition(model, effect);
                playVanillaParticleDelayed(model, effect, pos, visualLag);
            }
            case TIMELINE -> { /* script instruction — no built-in behaviour; set a custom handler */ }
        }
    }

    private static void playVanillaParticleDelayed(
            GenericModel model,
            AnimationEffect effect,
            @Nullable Point capturedPos,
            int delayTicks
    ) {
        if (capturedPos == null || effect.effect() == null || effect.effect().isBlank()) return;
        Particle particle;
        try {
            particle = Particle.fromKey(effect.effect());
        } catch (Exception invalidKey) {
            return;
        }
        if (particle == null) return; // not a vanilla particle — a custom handler should map it
        ParticlePacket packet = new ParticlePacket(particle, capturedPos, Vec.ZERO, 0f, 1);
        runWithVisualLag(delayTicks, () -> {
            if (!model.isDestroyed()) {
                model.getViewers().forEach(viewer -> viewer.sendPacket(packet));
            }
        });
    }

    private static void runWithVisualLag(int delayTicks, Runnable action) {
        if (delayTicks <= 0 || MinecraftServer.process() == null) {
            action.run();
            return;
        }
        MinecraftServer.getSchedulerManager().buildTask(action)
                .delay(TaskSchedule.tick(delayTicks))
                .schedule();
    }

    static @Nullable Key resolveSoundKey(AnimationEffect effect) {
        String raw = effect.effect();
        if (raw == null || raw.isBlank()) raw = effect.file();
        if (raw == null || raw.isBlank()) return null;
        raw = raw.trim();
        if (raw.endsWith(".ogg")) raw = raw.substring(0, raw.length() - 4);
        int slash = raw.lastIndexOf('/');
        if (raw.contains(":")) {
            try {
                return Key.key(raw.toLowerCase(Locale.ROOT));
            } catch (Exception ignored) {
                return null;
            }
        }
        String candidate = (slash >= 0 ? raw.substring(slash + 1) : raw).toLowerCase(Locale.ROOT);
        try {
            if (SoundEvent.fromKey("minecraft:" + candidate) != null) {
                return Key.key("minecraft", candidate);
            }
        } catch (Exception ignored) {
        }
        String sanitized = ca.atlasengine.resourcepack.ResourceNames.segment(candidate);
        try {
            return Key.key(ModelEngine.getSoundNamespace(), sanitized);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Sound.Source parseSoundSource(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return Sound.Source.NEUTRAL;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "master" -> Sound.Source.MASTER;
            case "music" -> Sound.Source.MUSIC;
            case "record", "records" -> Sound.Source.RECORD;
            case "weather" -> Sound.Source.WEATHER;
            case "block", "blocks" -> Sound.Source.BLOCK;
            case "hostile" -> Sound.Source.HOSTILE;
            case "player", "players" -> Sound.Source.PLAYER;
            case "ambient" -> Sound.Source.AMBIENT;
            case "voice" -> Sound.Source.VOICE;
            case "ui" -> Sound.Source.UI;
            default -> Sound.Source.NEUTRAL;
        };
    }

    private static Point effectPosition(GenericModel model, AnimationEffect effect) {
        if (effect.locator() != null && !effect.locator().isBlank()) {
            try {
                Point p = model.getLocator(effect.locator());
                if (p != null) return p;
            } catch (Exception ignored) {
            }
            try {
                Point p = model.getVFX(effect.locator());
                if (p != null) return p;
            } catch (Exception ignored) {
            }
        }
        return model.getPosition();
    }

    @Override
    public void stopAll() {
        if (fadingOnce != null) dropFadingOnce();
        if (playingOnce != null) {
            ModelAnimation once = this.animations.get(playingOnce);
            if (once != null) once.stop();
            this.lastEffectTick.remove(playingOnce);
            this.playingOnce = null;
            this.holdingOnce = null;
            this.playingOnceBlendTicks = 0;
            this.playingOnceFadeOutStarted = false;
        }
        this.callbacks.clear();
        this.callbackTimers.clear();
        for (ModelAnimation anim : this.repeating.values()) {
            anim.stop();
            this.lastEffectTick.remove(anim.name());
        }
        this.repeating.clear();
        this.activeRepeating = null;
        for (String lid : List.copyOf(layers.keySet())) {
            detachAndRemoveLayer(lid);
        }
        applyBoneVisibility();
        this.model.draw();
    }

    @Override
    public void destroy() {
        synchronized (schedulerLock) {
            if (destroyed) return;
            destroyed = true;
            endTickRequested = false;
            if (pendingTick != null) { pendingTick.cancel(); pendingTick = null; }
        }
        if (this.task != null) this.task.cancel();
        for (String lid : List.copyOf(layers.keySet())) {
            detachAndRemoveLayer(lid);
        }
        if (model instanceof GenericModelImpl standard) {
            standard.removeDestroyHook(destroyHook);
            standard.leaveClips(() -> animations.values().forEach(this::detachChannels));
            ca.atlasengine.multipart.ModelRenderDriver driver = this.ownedDriver;
            this.ownedDriver = null;
            if (driver != null && standard.isRenderDriver(driver) && !driver.animationHandlerDestroyed()) {
                standard.setRenderDriver(null);
            }
        }
    }

    /** Reinstalls the automatic GPU render driver after the model moved to a new instance. */
    @org.jetbrains.annotations.ApiStatus.Internal
    public void reinstallRenderDriver() {
        if (destroyed || !(model instanceof GenericModelImpl standard)) return;
        var previousDriver = standard.getRenderDriver();
        ModelEngine.installRenderDriver(standard, this);
        if (standard.getRenderDriver() != previousDriver) {
            this.ownedDriver = standard.getRenderDriver();
        }
    }

    /** Returns {@code true} if {@link #destroy()} has been called on this handler. */
    public boolean isDestroyed() {
        return destroyed;
    }

    @Override
    public Set<String> getAnimationNames() {
        return Collections.unmodifiableSet(this.animations.keySet());
    }

    @Override
    public @Nullable String getPlaying() {
        if (this.playingOnce != null) return this.playingOnce;
        return getRepeating();
    }

    @Override
    public @Nullable String getRepeating() {
        return activeRepeating != null ? activeRepeating.name() : null;
    }

    @Override
    public @Nullable ModelAnimation getAnimation(String animation) {
        return this.animations.get(animation);
    }

    @Override
    public Map<String, Integer> animationPriorities() {
        Map<String, Integer> priorities = new HashMap<>();
        for (Map.Entry<String, ModelAnimation> entry : animations.entrySet()) {
            priorities.put(entry.getKey(), entry.getValue().priority());
        }
        return priorities;
    }
}
