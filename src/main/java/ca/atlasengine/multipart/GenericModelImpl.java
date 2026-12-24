package ca.atlasengine.multipart;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.util.RGBLike;
import net.minestom.server.MinecraftServer;
import net.minestom.server.ServerProcess;
import net.minestom.server.collision.BoundingBox;
import net.minestom.server.collision.Shape;
import net.minestom.server.collision.SweepResult;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.metadata.display.AbstractDisplayMeta;
import net.minestom.server.entity.metadata.display.TextDisplayMeta;
import net.minestom.server.event.EventFilter;
import net.minestom.server.event.EventListener;
import net.minestom.server.event.EventNode;
import net.minestom.server.event.entity.EntityDespawnEvent;
import net.minestom.server.event.instance.InstanceUnregisterEvent;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.block.BlockFace;
import net.minestom.server.network.packet.server.SendablePacket;
import ca.atlasengine.multipart.animations.AnimationHandler;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.events.AnimationCompleteEvent;
import ca.atlasengine.multipart.events.ModelEvent;
import ca.atlasengine.multipart.model_bones.*;
import ca.atlasengine.multipart.model_bones.bone_types.HeadBone;
import ca.atlasengine.multipart.model_bones.bone_types.NametagBone;
import ca.atlasengine.multipart.model_bones.bone_types.RideableBone;
import ca.atlasengine.multipart.model_bones.display_entity.RootBoneEntity;
import ca.atlasengine.multipart.model_bones.display_entity.ModelBoneHeadDisplay;
import ca.atlasengine.multipart.model_bones.display_entity.ModelBonePartDisplay;
import ca.atlasengine.multipart.model_bones.misc.ModelBoneHitbox;
import ca.atlasengine.multipart.model_bones.misc.ModelBoneNametag;
import ca.atlasengine.multipart.model_bones.misc.ModelBoneSeat;
import ca.atlasengine.multipart.model_bones.misc.ModelBoneVFX;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jspecify.annotations.NonNull;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;

public abstract class GenericModelImpl implements GenericModel {
    protected final LinkedHashMap<String, ModelBone> parts = new LinkedHashMap<>();
    protected final Set<ModelBoneImpl> viewableBones = new LinkedHashSet<>();
    private final List<ModelBone> rootParts = new ArrayList<>();
    private final List<ModelBone> nonDisplayBones = new ArrayList<>();
    private int attachedDisplayModels;

    /** Called by {@link ModelBonePartDisplay} when child models attach or detach. */
    public void displayAttachmentChanged(int delta) {
        attachedDisplayModels = Math.max(0, attachedDisplayModels + delta);
    }
    private int cachedRootPartsCount = -1;

    private final Set<Player> viewers = ConcurrentHashMap.newKeySet();
    private final Map<String, Double> molangVariables = new ConcurrentHashMap<>();
    private final Map<String, Double> molangVariablesView = Collections.unmodifiableMap(molangVariables);
    private final EventNode<@NonNull ModelEvent> eventNode;
    private final Map<Player, RGBLike> playerGlowColors = Collections.synchronizedMap(new WeakHashMap<>());
    protected Instance instance;
    private Pos position;
    private double globalRotation;
    private double pitch;
    private boolean globalRotationInTransform;
    private double turnSpeed, targetYaw, targetPitch;
    private boolean turning, live, rotationUndrawn;
    private long lastTurnTick = Long.MIN_VALUE;
    private @Nullable RenderMode renderMode;
    private Quaternion globalDisplayRotation;

    @Override
    public Quaternion getGlobalDisplayRotation() {
        if (globalDisplayRotation == null) globalDisplayRotation = GenericModel.super.getGlobalDisplayRotation();
        return globalDisplayRotation;
    }


    /**
     * Include yaw/pitch in display transformations, avoiding separate per-bone rotation packets.
     * Configure before init. In this mode rotation setters update the next draw(), like scale;
     * animated models draw automatically, while static models must call draw() after changing pose.
     */
    public void setGlobalRotationInTransform(boolean enabled) {
        if (!parts.isEmpty()) throw new IllegalStateException("Configure display rotation before init");
        globalRotationInTransform = enabled;
    }

    @Override
    public boolean isGlobalRotationInTransform() { return globalRotationInTransform; }

    @Override
    public @NotNull RenderMode getRenderMode() {
        return renderMode != null ? renderMode : ModelEngine.getDefaultRenderMode();
    }

    @ApiStatus.Internal
    public boolean hasExplicitRenderMode() {
        return renderMode != null;
    }

    @Override
    public void setRenderMode(@NotNull RenderMode mode) {
        Objects.requireNonNull(mode, "RenderMode must not be null");
        if (!parts.isEmpty()) throw new IllegalStateException("Configure render mode before init");
        this.renderMode = mode;
    }

    private float globalScale = 1;
    private String renderState = "normal";
    private ModelRenderDriver renderDriver;
    private static final int VISUAL_HISTORY_CAPACITY = 16;
    private final ArrayDeque<VisualSnapshot> visualHistory = new ArrayDeque<>(VISUAL_HISTORY_CAPACITY);
    /** Locators somebody has asked for, and the tick they were last needed. Finding one is work, so it stops soon after. */
    private final Map<String, Long> trackedVisualLocators = new ConcurrentHashMap<>();
    private static final int LOCATOR_TRACKED_TICKS = 10;
    private long lastVisualHistoryTick = Long.MIN_VALUE;

    /** Snapshot of a bone's live world attachment pose for visual-lagged child models. */
    @ApiStatus.Internal
    public record AttachmentPose(Pos position, double yaw) {}

    private record VisualSnapshot(
            long tick,
            Pos position,
            double globalRotation,
            double pitch,
            Map<String, Point> locators,
            Map<String, AttachmentPose> attachments
    ) {}
    private final List<Runnable> destroyHooks = new ArrayList<>();
    private volatile boolean destroyed;
    private EventListener<EntityDespawnEvent> ownerDespawnListener;
    private EventListener<InstanceUnregisterEvent> instanceUnregisterListener;
    private Instance boundLifecycleInstance;
    private long posePredictionRevision;

    @Override
    public boolean isDestroyed() {
        return destroyed;
    }

    protected final void bindInstanceLifecycle(@Nullable Instance targetInstance) {
        unbindInstanceLifecycle();
        if (targetInstance == null) return;
        var node = targetInstance.eventNode();
        if (node == null) return;
        EventListener<InstanceUnregisterEvent> listener = EventListener.of(InstanceUnregisterEvent.class, _ -> destroy());
        node.addListener(listener);
        this.boundLifecycleInstance = targetInstance;
        this.instanceUnregisterListener = listener;
    }

    private void unbindInstanceLifecycle() {
        Instance previous = this.boundLifecycleInstance;
        EventListener<InstanceUnregisterEvent> listener = this.instanceUnregisterListener;
        this.boundLifecycleInstance = null;
        this.instanceUnregisterListener = null;
        if (previous != null && listener != null) {
            var node = previous.eventNode();
            if (node != null) node.removeListener(listener);
        }
    }

    private void unbindOwnerLifecycle() {
        Entity previous = this.owner;
        EventListener<EntityDespawnEvent> listener = this.ownerDespawnListener;
        this.ownerDespawnListener = null;
        if (previous != null && listener != null) {
            var node = previous.eventNode();
            if (node != null) node.removeListener(listener);
        }
    }

    /** Takes the clips of destroyed animation handlers off the bones. They stay until there is a new handler, for the last pose. */
    private final List<Runnable> formerClips = new ArrayList<>();
    @ApiStatus.Internal
    public void leaveClips(Runnable detach) { synchronized (formerClips) { formerClips.add(detach); } }
    @ApiStatus.Internal
    public void detachFormerClips() {
        List<Runnable> former;
        synchronized (formerClips) { former = List.copyOf(formerClips); formerClips.clear(); }
        former.forEach(Runnable::run);
    }

    @ApiStatus.Internal
    public void addDestroyHook(Runnable hook) {
        if (hook == null) return;
        synchronized (destroyHooks) {
            destroyHooks.add(hook);
        }
    }

    @ApiStatus.Internal
    public void removeDestroyHook(Runnable hook) {
        if (hook == null) return;
        synchronized (destroyHooks) {
            destroyHooks.remove(hook);
        }
    }
    private long appearanceRevision;
    /** Counts changes to what bones look like (glow, visibility, render state), not how they move. */
    @org.jetbrains.annotations.ApiStatus.Internal
    public long appearanceRevision() { return appearanceRevision; }
    @org.jetbrains.annotations.ApiStatus.Internal
    public void invalidateAppearance() { appearanceRevision++; }
    private long proceduralPoseRevision;
    @ApiStatus.Internal
    public long proceduralPoseRevision() { return proceduralPoseRevision; }
    @ApiStatus.Internal
    public void invalidateProceduralPose() { proceduralPoseRevision++; invalidatePosePrediction(); }

    /** Instance-thread revision for changes to future skeletal motion; ordinary ticks do not change it. */
    @ApiStatus.Internal
    public long posePredictionRevision() { return posePredictionRevision; }

    /** Custom pose APIs must call this when invalidating prepared render windows. */
    @ApiStatus.Internal
    public void invalidatePosePrediction() {
        posePredictionRevision++;
        // Attachment/hitbox queries made immediately after an API mutation must also
        // discard cached ancestor transforms, even before the next scheduled draw.
        ModelBoneImpl.beginDrawFrame();
    }

    public float getGlobalScale() { return globalScale; }
    public String getRenderState() { return renderState; }

    /** A visual driver may still be completing a transition after the last animation stops. */
    @ApiStatus.Internal
    public boolean hasRenderDriver() { return renderDriver != null; }
    /** Whether a new animation handler may install a driver. */
    @ApiStatus.Internal
    public boolean acceptsRenderDriver() { return renderDriver == null || renderDriver.replaceable(); }
    @ApiStatus.Internal
    public ModelRenderDriver getRenderDriver() { return renderDriver; }
    @ApiStatus.Internal
    public boolean isRenderDriver(ModelRenderDriver driver) { return renderDriver == driver; }
    @ApiStatus.Internal
    public boolean animationTickAtEnd() { return renderDriver != null && renderDriver.animationTickAtEnd(); }

    /** Installs an optional visual backend; replacing it restores and closes the previous one. */
    @ApiStatus.Internal
    public void setRenderDriver(ModelRenderDriver driver) {
        if (renderDriver == driver) return;
        if (renderDriver != null) renderDriver.close();
        renderDriver = driver;
    }

    protected record ModelBoneInfo(String name, Point pivot, Point rotation, JsonArray cubes, GenericModel model,
                                   float scale) {
    }

    protected final Map<Predicate<String>, Function<ModelBoneInfo, @Nullable ModelBone>> boneSuppliers = new LinkedHashMap<>();
    Function<ModelBoneInfo, ModelBone> defaultBoneSupplier = (info) -> new ModelBonePartDisplay(info.pivot, info.name, info.rotation, info.model, info.scale);

    private static final EventFilter<@NonNull ModelEvent, @NonNull GenericModel> MODEL_FILTER = EventFilter.from(ModelEvent.class, GenericModel.class, ModelEvent::model);

    public GenericModelImpl() {
        final ServerProcess process = MinecraftServer.process();
        if (process != null) {
            this.eventNode = process.eventHandler().map(this, MODEL_FILTER);
        } else {
            // Local nodes require a server process
            this.eventNode = null;
        }

        registerBoneSuppliers();
    }

    @Override
    public @NotNull EventNode<@NonNull ModelEvent> eventNode() {
        return eventNode;
    }

    @Override
    public double getGlobalRotation() {
        return globalRotation;
    }

    @Override
    public double getPitch(){
        return pitch;
    }

    public void setGlobalRotation(double yaw) {
        setGlobalRotation(yaw, 0.0f);
    }

    public void setGlobalRotation(double yaw, double pitch) {
        if (turnSpeed > 0 && live) {
            // Smooth rotation: remember where to face; turn() steps towards it once per tick.
            targetYaw = yaw;
            targetPitch = pitch;
            turning = true;
            return;
        }
        applyGlobalRotation(yaw, pitch);
    }

    private void applyGlobalRotation(double yaw, double pitch) {
        if (this.globalRotation == yaw && this.pitch == pitch) return;
        globalDisplayRotation = null;
        this.globalRotation = yaw;
        this.pitch = pitch;
        rotationUndrawn = true;

        for (ModelBoneImpl part : this.viewableBones) {
            part.setGlobalRotation(yaw, pitch);
        }
    }

    /** True when the rotation changed and no draw has sent it yet. */
    boolean rotationUndrawn() {
        return rotationUndrawn;
    }

    /** Its own detail distance, or less than 0 for the one in {@link GpuSettings}. */
    private volatile double detailDistance = -1;

    @Override
    public void setDetailDistance(double blocks) {
        if (!Double.isFinite(blocks) || blocks < 0) throw new IllegalArgumentException("Expected a finite, nonnegative value");
        detailDistance = blocks;
    }

    @Override
    public double getDetailDistance() {
        return detailDistance < 0 ? GpuSettings.getDetailDistance() : detailDistance;
    }

    @Override
    public void setTurnSpeed(double degreesPerTick) {
        if (!(degreesPerTick >= 0) || Double.isInfinite(degreesPerTick))
            throw new IllegalArgumentException("Turn speed must be zero or a positive number of degrees per tick");
        this.turnSpeed = degreesPerTick;
        if (degreesPerTick == 0 && turning) {
            turning = false;
            applyGlobalRotation(targetYaw, targetPitch);
        }
    }

    @Override
    public double getTurnSpeed() {
        return turnSpeed;
    }

    @Override
    public boolean turn() {
        live = true; // facings set before the first tick or draw place the model, they are not turns
        if (!turning) return false;
        long tick = instance == null ? lastTurnTick + 1 : instance.getWorldAge();
        if (tick == lastTurnTick) return false;
        lastTurnTick = tick;
        double yaw = turnTowards(globalRotation, targetYaw, turnSpeed);
        double pitch = turnTowards(this.pitch, targetPitch, turnSpeed);
        if (yaw == targetYaw && pitch == targetPitch) turning = false;
        boolean changed = yaw != globalRotation || pitch != this.pitch;
        applyGlobalRotation(yaw, pitch);
        return changed;
    }

    /** {@code from} moved towards {@code to} by at most {@code step} degrees, the short way round. */
    static double turnTowards(double from, double to, double step) {
        double difference = ((to - from) % 360 + 540) % 360 - 180;
        if (Math.abs(difference) <= step) return to;
        double turned = from + Math.copySign(step, difference);
        return ((turned + 180) % 360 + 360) % 360 - 180;
    }

    @Override
    public Pos getPosition() {
        return position;
    }

    public void setPosition(Pos pos) {
        Pos previous = this.position;
        this.position = pos;
        if (previous != null && pos != null && previous.samePoint(pos)) return;
        boolean deferHitbox = renderDriver != null && renderDriver.defersHitboxDrawUntilFrame();
        for (ModelBone part : this.parts.values()) {
            if (!deferHitbox || !(part instanceof ModelBoneHitbox)) {
                part.teleport(pos);
            }
        }
        if (renderDriver == null) updateLimitedLight();
    }

    @Override
    public BoneEntity generateRoot() {
        return new RootBoneEntity(this);
    }

    public void triggerAnimationEnd(String animation, AnimationHandler.AnimationDirection direction) {
        MinecraftServer.getGlobalEventHandler().call(new AnimationCompleteEvent(this, animation, direction));
    }

    public void init(@Nullable Instance instance, @NotNull Pos position) {
        init(instance, position, 1);
    }

    public void init(@Nullable Instance instance, @NotNull Pos position, float scale) {
        if (this.destroyed) throw new IllegalStateException("Cannot initialize a destroyed model");
        if (parts.isEmpty() && getRenderMode() != RenderMode.CPU && ModelEngine.hasRenderAssets(getId(), scale)) {
            globalRotationInTransform = true;
        }
        JsonObject loadedModel = ModelLoader.loadModel(getId());
        if (loadedModel == null) {
            throw new IllegalStateException("No model '" + getId() + "' in the loaded pack. A model ID is the path of its "
                    + ".bbmodel file in the models directory, extension included, for example \"gem_golem.bbmodel\"");
        }
        this.instance = instance;
        bindInstanceLifecycle(instance);
        this.position = position;
        this.globalScale = scale;
        this.setGlobalRotation(position.yaw(), position.pitch());

        loadBones(loadedModel, scale);
        applyBrightness();

        for (ModelBone modelBonePart : this.parts.values()) {
            if (modelBonePart instanceof ModelBoneViewable && modelBonePart instanceof ModelBoneImpl impl)
                viewableBones.add(impl);

            modelBonePart.spawn(instance, modelBonePart.calculatePosition()).join();
        }

        draw();

        this.setState("normal");
        finishWithoutAnimations();
    }

    private boolean usesGpu() {
        return instance != null && getRenderMode() != RenderMode.CPU && ModelEngine.hasRenderAssets(getId(), globalScale);
    }

    /** At the end of the tick, a model that has no animation handler by then is set up, or the console told why it cannot be. */
    private void finishWithoutAnimations() {
        if (getRenderMode() == RenderMode.CPU) return;
        MinecraftServer.getSchedulerManager().scheduleEndOfTick(usesGpu() ? this::installGpuWithoutAnimations : this::reportCpuFallback);
    }

    void reportCpuFallback() {
        if (!destroyed && renderDriver == null && instance != null && !usesGpu()) ModelEngine.reportCpuFallback(this);
    }

    /**
     * The animation handler installs the GPU driver, but a model may never get one. A handler that
     * is destroyed at once leaves its driver holding the pose; a later handler takes it over.
     */
    void installGpuWithoutAnimations() {
        if (destroyed || renderDriver != null || !usesGpu()) return;
        try {
            new ca.atlasengine.multipart.animations.AnimationHandlerImpl(this, false).destroy();
        } catch (IllegalStateException _) {
            // No GPU channel left or not in the pack: already logged, and there is no caller to tell.
        }
    }

    @Override
    public void setGlobalScale(float scale) {
        if (!Float.isFinite(scale)) throw new IllegalArgumentException("Model scale must be finite");
        // Standard hitbox resource/geometry failures must not leave a partially scaled model.
        // Arbitrary custom part setter failures remain the custom implementation's contract.
        for(ModelBone part:this.parts.values())if(part instanceof ModelBoneHitbox hitbox)
            hitbox.validateGlobalScale(scale);
        this.globalScale = scale;
        for (ModelBone modelBonePart : this.parts.values()) {
            modelBonePart.setGlobalScale(scale);
        }
    }

    private static final int FULL_BRIGHT = 15 << 4 | 15 << 20, WORLD_LIGHT = -1;
    /** As in the display's metadata; null until somebody chose. */
    private @Nullable Integer brightness;
    /** The least block light of a model with the world's light, and what its bones have now because of it. */
    private int minimumLight, limitedLight = WORLD_LIGHT;

    @Override
    public void setBrightness(int block, int sky) {
        if (block < 0 || block > 15 || sky < 0 || sky > 15)
            throw new IllegalArgumentException("Light must be 0 to 15, not " + block + " and " + sky);
        brightness = block << 4 | sky << 20;
        applyBrightness();
    }

    @Override
    public void useWorldLight() { useWorldLight(0); }

    @Override
    public void useWorldLight(int minimum) {
        if (minimum < 0 || minimum > 15) throw new IllegalArgumentException("Light must be 0 to 15, not " + minimum);
        brightness = WORLD_LIGHT;
        minimumLight = minimum;
        applyBrightness();
    }

    protected void applyBrightness() {
        if (brightness == null) return;
        limitedLight = limitsLight() ? worldLight() : brightness;
        parts.values().forEach(part -> part.setBrightnessOverride(limitedLight));
    }

    /** The client knows the world's light but no limit to it, so with one the bones get theirs from here. */
    private boolean limitsLight() { return brightness != null && brightness == WORLD_LIGHT && minimumLight > 0; }

    private void updateLimitedLight() {
        if (limitsLight() && limitedLight != worldLight()) applyBrightness();
    }

    /**
     * The brightness for a display that is not where the model is, as the GPU's is not: it can be in the
     * ground. The client would take the world's light from there, so it is looked up at the model instead.
     */
    @ApiStatus.Internal
    public int displayBrightness() {
        if (brightness == null) return FULL_BRIGHT;
        return brightness == WORLD_LIGHT ? worldLight() : brightness;
    }

    private int worldLight() {
        if (instance == null) return FULL_BRIGHT;
        var range = instance.getCachedDimensionType();
        int block = minimumLight, sky = 0;
        // The block above counts too: a model may stand a little in the floor.
        for (int up = 0; up <= 1; up++) {
            int x = position.blockX(), y = position.blockY() + up, z = position.blockZ();
            if (y < range.minY() || y >= range.maxY() || !instance.isChunkLoaded(position)) continue;
            block = Math.max(block, instance.getBlockLight(x, y, z));
            sky = Math.max(sky, instance.getSkyLight(x, y, z));
        }
        return block << 4 | sky << 20;
    }

    protected void registerBoneSuppliers() {
        boneSuppliers.put(name -> name.equals("nametag") || name.equals("tag_name"), (info) -> new ModelBoneNametag(info.pivot, info.name, info.rotation, info.model, info.scale));
        boneSuppliers.put(name -> name.contains("hitbox"), (info) -> {
            if (info.cubes == null || info.cubes.isEmpty()) return null;

            JsonObject cube = info.cubes.get(0).getAsJsonObject();
            Point sizePoint = ModelEngine.getPos(cube.get("size")).orElse(Vec.ZERO);
            Point pivotPoint = ModelEngine.getPos(cube.get("pivot")).orElse(Vec.ZERO);

            var newOffset = pivotPoint.mul(-1, 1, 1);
            return new ModelBoneHitbox(info.pivot, info.name, info.rotation, info.model, newOffset, sizePoint.x(), sizePoint.y(), info.cubes, true, info.scale);
        });
        boneSuppliers.put(name -> name.contains("vfx"), (info) -> new ModelBoneVFX(info.pivot, info.name, info.rotation, info.model, info.scale));
        boneSuppliers.put(name -> name.contains("seat"), (info) -> new ModelBoneSeat(info.pivot, info.name, info.rotation, info.model, info.scale));
        boneSuppliers.put(name -> name.equals("head"), (info) -> new ModelBoneHeadDisplay(info.pivot, info.name, info.rotation, info.model, info.scale));
    }

    protected void loadBones(JsonObject loadedModel, float scale) {
        JsonArray bones = loadedModel.get("minecraft:geometry").getAsJsonArray().get(0).getAsJsonObject().get("bones").getAsJsonArray();

        // Build bones
        for (JsonElement bone : bones) {
            JsonElement pivot = bone.getAsJsonObject().get("pivot");
            String name = bone.getAsJsonObject().get("name").getAsString();

            Point boneRotation = ModelEngine.getPos(bone.getAsJsonObject().get("rotation")).orElse(Pos.ZERO).mul(-1, -1, 1);
            Point pivotPos = ModelEngine.getPos(pivot).orElse(Pos.ZERO).mul(-1, 1, 1);

            if (bone.getAsJsonObject().has("locator")) { // position-only locator bone (see getLocator)
                parts.put(name, new ModelBoneVFX(pivotPos, name, boneRotation, this, scale));
                continue;
            }

            Function<ModelBoneInfo, ? extends @Nullable ModelBone> supplier = defaultBoneSupplier;
            for (Map.Entry<Predicate<String>, Function<ModelBoneInfo, @Nullable ModelBone>> entry : this.boneSuppliers.entrySet()) {
                if (entry.getKey().test(name)) {
                    supplier = entry.getValue();
                    break;
                }
            }

            ModelBone created = supplier.apply(new ModelBoneInfo(name, pivotPos, boneRotation, bone.getAsJsonObject().getAsJsonArray("cubes"), this, scale));
            if (created != null) {
                parts.put(name, created);
            }
        }

        // Link parents
        for (JsonElement bone : bones) {
            String name = bone.getAsJsonObject().get("name").getAsString();
            JsonElement parent = bone.getAsJsonObject().get("parent");
            String parentString = parent == null || parent.isJsonNull() ? null : parent.getAsString();

            if (parentString != null) {
                ModelBone child = this.parts.get(name);
                ModelBone parentBone = this.parts.get(parentString);

                if (child == null || parentBone == null) continue;

                child.setParent(parentBone);
                parentBone.addChild(child);
            }
        }

        rebuildRootParts();
    }

    private void rebuildRootParts() {
        rootParts.clear();
        nonDisplayBones.clear();
        for (ModelBone part : this.parts.values()) {
            if (part.getParent() == null) rootParts.add(part);
            if (!(part instanceof ModelBonePartDisplay)) nonDisplayBones.add(part);
        }
        cachedRootPartsCount = this.parts.size();
    }

    public Instance getInstance() {
        return instance;
    }

    /**
     * Transfers this initialized model (and all of its bone entities) to {@code targetInstance}
     * at {@code targetPosition}. Any active render driver is detached before the move so callers
     * (such as {@link ModelEntity#setInstance}) can reinstall a fresh driver bound to the new
     * instance.
     */
    @ApiStatus.Internal
    public CompletableFuture<Void> setInstance(@NotNull Instance targetInstance, @NotNull Pos targetPosition) {
        Objects.requireNonNull(targetInstance, "targetInstance must not be null");
        Objects.requireNonNull(targetPosition, "targetPosition must not be null");
        if (destroyed) return CompletableFuture.completedFuture(null);
        if (this.instance == targetInstance) {
            setPosition(targetPosition);
            return CompletableFuture.completedFuture(null);
        }
        // Detach viewers from the old instance and close any driver bound to it.
        for (Player viewer : List.copyOf(this.viewers)) {
            removeViewer(viewer);
        }
        setRenderDriver(null);
        this.instance = targetInstance;
        bindInstanceLifecycle(targetInstance);
        this.position = targetPosition;
        this.visualHistory.clear();
        this.lastVisualHistoryTick = Long.MIN_VALUE;
        var moves = new ArrayList<CompletableFuture<Void>>(this.parts.size());
        for (ModelBone part : this.parts.values()) {
            moves.add(part.moveToInstance(targetInstance, part.calculatePosition()));
        }
        return CompletableFuture.allOf(moves.toArray(CompletableFuture[]::new)).thenRun(() -> {
            draw();
            finishWithoutAnimations();
        });
    }

    private Entity owner;

    @Override
    public Entity getOwner() {
        return owner;
    }

    @Override
    public void setOwner(@Nullable Entity owner) {
        if (this.owner == owner) return;
        unbindOwnerLifecycle();
        this.owner = owner;
        if (owner != null && !this.destroyed) {
            var node = owner.eventNode();
            if (node != null) {
                EventListener<EntityDespawnEvent> listener = EventListener.of(EntityDespawnEvent.class, _ -> destroy());
                node.addListener(listener);
                this.ownerDespawnListener = listener;
            }
        }
    }

    public void setState(String state) {
        if (!state.equals(this.renderState)) invalidateAppearance();
        this.renderState = state;
        for (ModelBoneImpl part : viewableBones) {
            part.setState(state);
        }
    }

    public ModelBone getPart(String boneName) {
        return this.parts.get(boneName);
    }

    public void draw() {
        turn();
        rotationUndrawn = false;
        ModelBoneImpl.beginDrawFrame();
        if (renderDriver != null) {
            followCarryingPlayer();
            renderDriver.beforeDraw();
        }
        if (cachedRootPartsCount != this.parts.size()) rebuildRootParts();
        if (renderDriver != null && renderDriver.suppressesVisualBones() && attachedDisplayModels == 0) {
            for (int i = 0, n = nonDisplayBones.size(); i < n; i++) {
                nonDisplayBones.get(i).draw();
            }
            recordVisualLagSnapshot();
            return;
        }
        updateLimitedLight();
        for (int i = 0, n = rootParts.size(); i < n; i++) {
            rootParts.get(i).draw();
        }
        recordVisualLagSnapshot();
    }

    @Override
    public int getVisualLagTicks() {
        ModelRenderDriver driver = this.renderDriver;
        return driver == null ? 0 : Math.max(0, driver.playbackLagTicks());
    }

    private void recordVisualLagSnapshot() {
        int lag = getVisualLagTicks();
        if (lag <= 0) {
            if (!visualHistory.isEmpty()) {
                visualHistory.clear();
                lastVisualHistoryTick = Long.MIN_VALUE;
            }
            return;
        }
        Instance inst = this.instance;
        long tick = inst != null ? inst.getWorldAge() : (lastVisualHistoryTick == Long.MIN_VALUE ? 0L : lastVisualHistoryTick + 1L);
        Map<String, Point> locMap = null;
        if (!trackedVisualLocators.isEmpty()) {
            for (var tracked : trackedVisualLocators.entrySet()) {
                if (tick - tracked.getValue() > LOCATOR_TRACKED_TICKS) continue;
                Point p = getLocator(tracked.getKey());
                if (locMap == null) locMap = new HashMap<>();
                if (p != null) locMap.put(tracked.getKey(), p);
            }
        }
        Map<String, AttachmentPose> attachMap = null;
        if (attachedDisplayModels > 0) {
            attachMap = new HashMap<>();
            for (ModelBone part : this.parts.values()) {
                if (part instanceof ModelBonePartDisplay display && !display.getAttachedModels().isEmpty() && display.getOffset() != null) {
                    Point pos = display.getPosition();
                    double yaw = -display.worldRotation().toEuler().y() + getGlobalRotation();
                    attachMap.put(display.getName(), new AttachmentPose(new Pos(pos.x(), pos.y(), pos.z()), yaw));
                }
            }
        }
        VisualSnapshot snap = new VisualSnapshot(
                tick,
                getPosition(),
                getGlobalRotation(),
                getPitch(),
                locMap == null ? Map.of() : locMap,
                attachMap == null ? Map.of() : attachMap
        );
        if (!visualHistory.isEmpty() && lastVisualHistoryTick == tick) {
            visualHistory.removeLast();
        } else {
            lastVisualHistoryTick = tick;
            while (visualHistory.size() >= VISUAL_HISTORY_CAPACITY) {
                visualHistory.removeFirst();
            }
        }
        visualHistory.addLast(snap);
    }

    /** An effect is about to start here, once clients show this tick: from this one on its locators are kept again. */
    @ApiStatus.Internal
    public void expectVisualLocator(@Nullable String name) {
        if (getVisualLagTicks() <= 0 || visualHistory.isEmpty()) return;
        long tick = lastVisualHistoryTick;
        if (name != null && !name.isBlank()) trackedVisualLocators.putIfAbsent(name, Long.MIN_VALUE / 2);
        VisualSnapshot last = visualHistory.peekLast();
        Map<String, Point> locators = null;
        for (var tracked : trackedVisualLocators.entrySet()) {
            tracked.setValue(tick);
            if (last.locators().containsKey(tracked.getKey())) continue;
            Point p = getLocator(tracked.getKey());
            if (p == null) continue;
            if (locators == null) locators = new HashMap<>(last.locators());
            locators.put(tracked.getKey(), p);
        }
        if (locators == null) return;
        visualHistory.removeLast();
        visualHistory.addLast(new VisualSnapshot(last.tick(), last.position(), last.globalRotation(), last.pitch(), locators, last.attachments()));
    }

    private @Nullable VisualSnapshot visualSnapshotForDelay(int delay) {
        if (delay <= 0 || visualHistory.isEmpty()) return null;
        Instance inst = this.instance;
        long currentTick = inst != null ? inst.getWorldAge() : lastVisualHistoryTick;
        long targetTick = currentTick - delay;
        VisualSnapshot best = visualHistory.peekFirst();
        for (VisualSnapshot s : visualHistory) {
            if (s.tick() <= targetTick) {
                best = s;
            } else {
                break;
            }
        }
        return best;
    }

    private @Nullable VisualSnapshot visualSnapshot(int clientInterpolationTicks) {
        int delay = Math.max(0, getVisualLagTicks() - Math.max(0, clientInterpolationTicks));
        return visualSnapshotForDelay(delay);
    }

    @ApiStatus.Internal
    public @Nullable AttachmentPose getVisualAttachmentPose(String boneName, int delayTicks) {
        if (boneName == null || delayTicks <= 0) return null;
        VisualSnapshot snap = visualSnapshotForDelay(delayTicks);
        return snap == null ? null : snap.attachments().get(boneName);
    }

    @Override
    public @Nullable Point getVisualLocator(String name, int clientInterpolationTicks) {
        if (name == null) return null;
        trackedVisualLocators.put(name, instance != null ? instance.getWorldAge() : Math.max(0, lastVisualHistoryTick));
        VisualSnapshot snap = visualSnapshot(clientInterpolationTicks);
        if (snap != null) {
            Point p = snap.locators().get(name);
            if (p != null) return p;
            // First query before this locator was tracked in visualHistory: shift live local offset
            // onto the delayed root snapshot so rigid motion is still phase-aligned immediately.
            Point live = getLocator(name);
            if (live != null) {
                Point local = live.sub(getPosition());
                double dYawRad = Math.toRadians(snap.globalRotation() - getGlobalRotation());
                if (Math.abs(dYawRad) > 1e-6) {
                    double c = Math.cos(dYawRad), s = Math.sin(dYawRad);
                    local = new Vec(local.x() * c - local.z() * s, local.y(), local.x() * s + local.z() * c);
                }
                return snap.position().add(local);
            }
            return null;
        }
        return getLocator(name);
    }

    @Override
    public Pos getVisualPosition(int clientInterpolationTicks) {
        VisualSnapshot snap = visualSnapshot(clientInterpolationTicks);
        return snap != null ? snap.position() : getPosition();
    }

    @Override
    public double getVisualGlobalRotation(int clientInterpolationTicks) {
        VisualSnapshot snap = visualSnapshot(clientInterpolationTicks);
        return snap != null ? snap.globalRotation() : getGlobalRotation();
    }

    @Override
    public double getVisualPitch(int clientInterpolationTicks) {
        VisualSnapshot snap = visualSnapshot(clientInterpolationTicks);
        return snap != null ? snap.pitch() : getPitch();
    }

    @Override
    public void destroy() {
        List<Runnable> hooks;
        synchronized (destroyHooks) {
            if (this.destroyed) return;
            this.destroyed = true;
            hooks = destroyHooks.isEmpty() ? List.of() : List.copyOf(destroyHooks);
            destroyHooks.clear();
        }
        unbindOwnerLifecycle();
        unbindInstanceLifecycle();
        this.owner = null;

        for (Runnable hook : hooks) {
            hook.run();
        }

        // Cascade destruction to any child models still attached to this model's bones.
        List<GenericModel> attachedChildren = new ArrayList<>();
        for (ModelBone bone : this.parts.values()) {
            attachedChildren.addAll(bone.getAttachedModels());
        }
        for (GenericModel child : attachedChildren) {
            if (child != null && child != this) {
                child.destroy();
            }
        }

        if (renderDriver != null) { renderDriver.modelDestroyed(); renderDriver = null; }
        for (ModelBone modelBonePart : this.parts.values()) {
            modelBonePart.destroy();
        }

        this.viewableBones.clear();
        this.parts.clear();
        this.rootParts.clear();
        this.cachedRootPartsCount = -1;
        this.viewers.clear();
        this.playerGlowColors.clear();
        this.instance = null;
        final ServerProcess process = MinecraftServer.process();
        if (process != null && this.eventNode != null) {
            process.eventHandler().unmap(this);
        }
    }

    @Override
    public Point getVFX(String name) {
        ModelBone found = this.parts.get(name);
        if (found == null) return null;
        return found.getPosition();
    }

    @Override
    public void setBoneVisible(String boneName, boolean visible) {
        ModelBone bone = this.parts.get(boneName);
        if (bone != null) bone.setVisible(visible);
    }

    @Override
    public Point getLocator(String name) {
        ModelBone found = this.parts.get(name);
        return found == null ? null : found.getPosition();
    }

    @Override
    public @Nullable Point getLocatorRotation(String name) {
        ModelBone found = this.parts.get(name);
        if (found == null) return null;
        if (found instanceof ModelBoneImpl impl) {
            return getGlobalDisplayRotation().multiply(impl.worldRotation()).toEuler();
        }
        return found.calculateRotation();
    }

    private static String normalizeMolangVariableName(String name) {
        Objects.requireNonNull(name, "Molang variable name must not be null");
        String lower = name.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("variable.")) lower = lower.substring(9);
        else if (lower.startsWith("v.")) lower = lower.substring(2);
        if (lower.isEmpty()) throw new IllegalArgumentException("Molang variable name must not be empty");
        return lower;
    }

    @Override
    public void setMolangVariable(String name, double value) {
        if (!Double.isFinite(value)) throw new IllegalArgumentException("Molang variable value must be finite");
        String key = normalizeMolangVariableName(name);
        Double prev = molangVariables.put(key, value);
        if (prev == null || Double.compare(prev, value) != 0) {
            invalidateProceduralPose();
        }
    }

    @Override
    public double getMolangVariable(String name) {
        if (name == null || name.isBlank()) return 0.0;
        String lower = name.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("variable.")) lower = lower.substring(9);
        else if (lower.startsWith("v.")) lower = lower.substring(2);
        return molangVariables.getOrDefault(lower, 0.0);
    }

    @Override
    public Map<String, Double> getMolangVariables() {
        return molangVariables.isEmpty() ? Map.of() : molangVariablesView;
    }

    @Override
    public Point getBonePoint(String boneName, Point geometryPoint) {
        ModelBone found = this.parts.get(boneName);
        if (found == null || geometryPoint == null) return null;
        // Generated geometry is quarter-scale and mirrors Blockbench X when bones load.
        Point local = new Vec(-geometryPoint.x(), geometryPoint.y(), geometryPoint.z());
        Point animated = found.applyTransform(local);
        Point world = getGlobalDisplayRotation().transform(animated.sub(getPivot())).add(getPivot()).div(4).mul(globalScale);
        return world.add(getPosition());
    }

    @Override
    public void setHeadRotation(String name, double rotation) {
        ModelBone found = this.parts.get(name);
        if (found instanceof HeadBone head) head.setRotation(rotation);
    }

    public @NotNull List<ModelBone> getParts() {
        ArrayList<ModelBone> result=new ArrayList<>();
        Set<ModelBone> seen=Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<ModelBone> pending=new ArrayDeque<>(parts.values().stream().filter(Objects::nonNull).toList());
        while(!pending.isEmpty()) {
            ModelBone bone=pending.removeFirst();
            if(!seen.add(bone))continue;
            result.add(bone);pending.addAll(bone.getChildren());
        }
        return result;
    }

    public Pos getPivot() {
        return Pos.ZERO;
    }

    public Pos getGlobalOffset() {
        return Pos.ZERO;
    }

    public Point getDiff(String boneName) {
        return ModelEngine.diffMappings.get(getId() + "/" + boneName);
    }

    public Point getOffset(String boneName) {
        return ModelEngine.offsetMappings.get(getId() + "/" + boneName);
    }

    @Override
    public boolean isViewer(@NotNull Player player) {
        return this.viewers.contains(player);
    }

    @Override
    public void sendPacketToViewers(@NotNull SendablePacket packet) {
        for (Player viewer : this.viewers) {
            viewer.sendPacket(packet);
        }
    }

    @Override
    public void sendPacketsToViewers(@NotNull Collection<? extends SendablePacket> packets) {
        for (Player viewer : this.viewers) {
            for (SendablePacket packet : packets) {
                viewer.sendPacket(packet);
            }
        }
    }

    @Override
    public void sendPacketsToViewers(@NotNull SendablePacket @NonNull ... packets) {
        for (Player viewer : this.viewers) {
            for (SendablePacket packet : packets) {
                viewer.sendPacket(packet);
            }
        }
    }

    @Override
    public void sendPacketToViewersAndSelf(@NotNull SendablePacket packet) {
        sendPacketToViewers(packet);
    }

    @Override
    public @NotNull Audience getViewersAsAudience() {
        return Audience.audience(viewers);
    }

    @Override
    public @NotNull Iterable<? extends Audience> getViewersAsAudiences() {
        return List.of(getViewersAsAudience());
    }

    @Override
    public boolean addViewer(@NotNull Player player) {
        getParts().forEach(part -> part.addViewer(player));
        RootBoneEntity.refreshModelPassengers(this,player);

        var foundPlayerGlowing = this.playerGlowColors.get(player);
        if (foundPlayerGlowing != null)
            this.viewableBones.forEach(part -> part.setGlowing(player, foundPlayerGlowing));

        boolean added = this.viewers.add(player);
        if (added && renderDriver != null) renderDriver.viewerAdded(player);
        return added;
    }

    @Override
    public boolean removeViewer(@NotNull Player player) {
        getParts().forEach(part -> part.removeViewer(player));
        boolean removed = this.viewers.remove(player);
        if (removed && renderDriver != null) renderDriver.viewerRemoved(player);
        return removed;
    }

    private @Nullable Player carryingPlayer;
    /**
     * The client moves passengers with their vehicle by itself. A GPU model has no display per
     * part to carry, so it is put where they ride for as long as they do.
     */
    private void followCarryingPlayer() {
        if (carryingPlayer == null) return;
        if (carryingPlayer.isRemoved() || carryingPlayer.getInstance() != instance
                || getParts().stream().noneMatch(part -> part.getEntity() != null && carryingPlayer.getPassengers().contains(part.getEntity()))) {
            carryingPlayer = null;
            return;
        }
        setPosition(carryingPlayer.getPosition().add(0, carryingPlayer.getBoundingBox().height(), 0).withView(position));
    }

    @Override
    public void addPartsAsPassengers(Player player) {
        carryingPlayer = player;
        getParts().forEach(part -> {
            if (part.getEntity() == null) return;
            try {
                player.addPassenger(part.getEntity());
            } catch (IllegalStateException _) {

            }
        });
    }

    @Override
    public @NotNull Set<@NotNull Player> getViewers() {
        // live unmodifiable view (viewers is a concurrent key-set, safe to iterate) instead of a fresh
        // Set.copyOf on every call — the per-tick metadata flush of every bone reads this.
        return Collections.unmodifiableSet(this.viewers);
    }

    @Override
    public boolean isFaceFull(@NotNull BlockFace face) {
        return true;
    }

    @Override
    public boolean isOccluded(@NotNull Shape shape, @NotNull BlockFace blockFace) {
        return false;
    }

    @Override
    public @NotNull Point relativeStart() { return collisionExtent(true); }

    private Point collisionExtent(boolean minimum) {
        double bx = 0, by = 0, bz = 0;
        boolean found = false;
        for (ModelBone part : parts.values()) {
            if (!(part instanceof ModelBoneHitbox)) continue;
            for (ModelBone child : part.getChildren()) {
                Entity entity = child.getEntity();
                if (entity == null) continue;
                Point rel = minimum ? entity.relativeStart() : entity.relativeEnd();
                Pos ep = entity.getPosition();
                double nx = rel.x() + ep.x();
                double ny = rel.y() + ep.y();
                double nz = rel.z() + ep.z();
                if (!found) {
                    bx = nx; by = ny; bz = nz;
                    found = true;
                } else if (minimum) {
                    if (nx < bx) bx = nx;
                    if (ny < by) by = ny;
                    if (nz < bz) bz = nz;
                } else {
                    if (nx > bx) bx = nx;
                    if (ny > by) by = ny;
                    if (nz > bz) bz = nz;
                }
            }
        }
        return !found ? Vec.ZERO : new Vec(bx, by, bz).sub(getPosition());
    }

    @Override
    public @NotNull Point relativeEnd() { return collisionExtent(false); }

    @Override
    public boolean intersectBox(@NotNull Point point, @NotNull BoundingBox boundingBox) {
        Pos modelPos = getPosition();
        for (ModelBone part : parts.values()) {
            if (!(part instanceof ModelBoneHitbox)) continue;
            for (ModelBone child : part.getChildren()) {
                Entity entity = child.getEntity();
                if (entity == null) continue;
                if (entity.getBoundingBox().intersectBox(entity.getPosition().sub(modelPos).add(point), boundingBox)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    @ApiStatus.Experimental
    public boolean intersectBoxSwept(@NotNull Point rayStart, @NotNull Point rayDirection, @NotNull Point shapePos, @NotNull BoundingBox moving, @NotNull SweepResult finalResult) {
        throw new UnsupportedOperationException("Not implemented");
    }

    @Override
    public void setGlowing(RGBLike color) {
        this.viewableBones.forEach(part -> part.setGlowing(color));
    }

    @Override
    public void removeGlowing() {
        this.viewableBones.forEach(ModelBoneImpl::removeGlowing);
    }

    @Override
    public void setGlowing(Player player, RGBLike color) {
        this.playerGlowColors.put(player, color);
        this.viewableBones.forEach(part -> part.setGlowing(player, color));
    }

    @Override
    public void removeGlowing(Player player) {
        this.playerGlowColors.remove(player);
        this.viewableBones.forEach(part -> part.removeGlowing(player));
    }

    @Override
    public void attachModel(GenericModel model, String boneName) {
        ModelBone bone = this.parts.get(boneName);
        if (bone != null) bone.attachModel(model);
    }

    @Override
    public void detachModel(GenericModel model, String boneName) {
        ModelBone bone = this.parts.get(boneName);
        if (bone != null) bone.detachModel(model);
    }

    @Override
    public Map<String, List<GenericModel>> getAttachedModels() {
        Map<String, List<GenericModel>> attached = new HashMap<>();
        for (ModelBone part : this.parts.values()) {
            attached.put(part.getName(), part.getAttachedModels());
        }
        return attached;
    }

    @Override
    public void mountEntity(String name, Entity entity) {
        if (this.parts.get(name) instanceof RideableBone rideable) rideable.addPassenger(entity);
    }

    @Override
    public void dismountEntity(String name, Entity entity) {
        if (this.parts.get(name) instanceof RideableBone rideable) rideable.removePassenger(entity);
    }

    @Override
    public List<Entity> getPassengers(String name) {
        if (this.parts.get(name) instanceof RideableBone rideable) return rideable.getPassengers();
        return Collections.emptyList();
    }

    @Override
    public void bindNametag(String name, Entity nametag) {
        if (this.parts.get(name) instanceof NametagBone nametagBone) nametagBone.bind(nametag);
    }

    @Override
    public Entity setNametag(String name, Component text) {
        if (!(this.parts.get(name) instanceof NametagBone nametagBone)) return null;
        Entity display = new Entity(EntityType.TEXT_DISPLAY);
        var meta = (TextDisplayMeta) display.getEntityMeta();
        meta.setText(text);
        meta.setBillboardRenderConstraints(AbstractDisplayMeta.BillboardConstraints.CENTER);
        display.setNoGravity(true);
        if (getInstance() != null) display.setInstance(getInstance(), getPosition());
        nametagBone.bind(display);
        return display;
    }

    @Override
    public void unbindNametag(String name) {
        if (this.parts.get(name) instanceof NametagBone nametagBone) nametagBone.unbind();
    }

    @Override
    public Entity getNametag(String name) {
        if (this.parts.get(name) instanceof NametagBone nametagBone) return nametagBone.getNametag();
        return null;
    }
}
