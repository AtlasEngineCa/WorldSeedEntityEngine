package ca.atlasengine.multipart;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.util.RGBLike;
import net.minestom.server.Viewable;
import net.minestom.server.collision.Shape;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.Player;
import net.minestom.server.event.EventHandler;
import net.minestom.server.instance.Instance;
import ca.atlasengine.multipart.animations.AnimationHandler;
import ca.atlasengine.multipart.events.ModelEvent;
import ca.atlasengine.multipart.model_bones.BoneEntity;
import ca.atlasengine.multipart.model_bones.ModelBone;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jspecify.annotations.NonNull;

import java.util.Collection;
import java.util.List;
import java.util.Map;

public interface GenericModel extends Viewable, EventHandler<@NonNull ModelEvent>, Shape, AutoCloseable {
    /**
     * Create a simple model backed by the given compiled model ID without writing a custom subclass.
     *
     * @param id compiled model ID (for example {@code "gem_golem.bbmodel"})
     * @return a new uninitialized model instance
     */
    static @NotNull GenericModel of(@NotNull String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Model id must not be null or blank");
        }
        return new GenericModelImpl() {
            @Override
            public String getId() {
                return id;
            }
        };
    }
    /**
     * Get the ID of the model
     *
     * @return the model ID
     */
    String getId();

    /**
     * Get the pivot point of the model. Used for global rotation
     *
     * @return the global rotation pivot point
     */
    Point getPivot();

    /**
     * Get the rotation of the model on the X axis
     *
     * @return the pitch
     */
    double getPitch();

    /** Whether display orientation is included in the transformation sent by draw(). */
    default boolean isGlobalRotationInTransform() { return false; }

    /**
     * Include global yaw/pitch inside display transformations instead of sending separate per-bone
     * rotation packets. Must be configured before {@link #init(Instance, Pos)}.
     */
    default void setGlobalRotationInTransform(boolean enabled) {}

    /**
     * Get the effective render mode for this model (defaults to {@link ModelEngine#getDefaultRenderMode()}).
     *
     * @return the effective render mode
     */
    default @NotNull RenderMode getRenderMode() { return ModelEngine.getDefaultRenderMode(); }

    /**
     * Configure how this model selects between GPU render-pack rendering and standard CPU display
     * entities. Must be configured before {@link #init(Instance, Pos)}.
     *
     * @param mode desired render mode
     */
    default void setRenderMode(@NotNull RenderMode mode) {}

    /** Vanilla fixed-display orientation, before its local transformation. */
    @ApiStatus.Internal
    default Quaternion getGlobalDisplayRotation() {
        return new Quaternion(new Vec(0, -(180 + getGlobalRotation()), 0))
                .multiply(new Quaternion(new Vec(Math.clamp(getPitch(), -90d, 90d), 0, 0)));
    }


    /**
     * Smooth rotation: the most the model turns per tick, in degrees. With a limit,
     * {@link #setGlobalRotation(double, double)} sets the facing to turn towards and the model
     * gets there the short way round, one step per tick, when it is drawn; 20 gives a half turn
     * in under half a second. 0, the default, turns at once. A facing set before the model is
     * first drawn or ticked places it and is not smoothed.
     */
    default void setTurnSpeed(double degreesPerTick) {
        if (degreesPerTick != 0) throw new UnsupportedOperationException("This model does not support a turn speed");
    }

    /** See {@link #setTurnSpeed}. */
    default double getTurnSpeed() { return 0; }

    /**
     * {@link GpuSettings#setDetailDistance} for this model only, such as a boss that players see from afar.
     * {@code 0} always draws every face. It has no effect on a model that is drawn on the CPU.
     */
    default void setDetailDistance(double blocks) {}

    /** See {@link #setDetailDistance}. */
    default double getDetailDistance() { return GpuSettings.getDetailDistance(); }

    /**
     * Takes this tick's step towards the facing last set, if {@link #setTurnSpeed} is on.
     * {@link #draw()} does this already; call it only for a model that is not drawn every tick.
     *
     * @return true if the model's rotation changed
     */
    default boolean turn() { return false; }

    /**
     * Get the rotation of the model on the Y axis
     *
     * @return the global rotation
     */
    double getGlobalRotation();

    /**
     * Set the rotation of the model on the Y axis
     *
     * @param rotation new global rotation
     */
    void setGlobalRotation(double rotation);

    /**
     * Set the rotation of the model on the Y and X axis
     *
     * @param yaw   new global rotation
     * @param pitch new pitch
     */
    void setGlobalRotation(double yaw, double pitch);

    /**
     * Get the position offset for drawing the model
     *
     * @return the position
     */
    Point getGlobalOffset();

    /**
     * Get the position the model is being drawn at
     *
     * @return the model position
     */
    Pos getPosition();

    /**
     * Set the position of the model
     *
     * @param pos new model position
     */
    void setPosition(Pos pos);

    /**
     * Set the state of the model. By default, `normal` and `hit` are supported
     *
     * @param state the new state
     */
    void setState(String state);

    /**
     * Get the current texture state of the model (defaults to {@code "normal"}).
     *
     * @return current state name
     */
    default String getRenderState() { return "normal"; }

    /**
     * Spawn the model's bones into the given instance at the given position. Usually called for you by
     * {@link ModelEntity}; call it directly only when driving a model without a {@link ModelEntity}.
     *
     * @param instance the instance to spawn in
     * @param position the position to spawn at
     */
    void init(@Nullable Instance instance, @NotNull Pos position);

    /**
     * Spawn the model's bones into the given instance at the given position and uniform scale.
     *
     * @param instance the instance to spawn in
     * @param position the position to spawn at
     * @param scale    uniform model scale
     */
    default void init(@Nullable Instance instance, @NotNull Pos position, float scale) {
        init(instance, position);
        if (scale != 1.0f) setGlobalScale(scale);
    }

    /**
     * Destroy the model, its bones, any bound {@link AnimationHandler}, and any still-attached child models.
     * Safe to call more than once (subsequent calls are no-ops).
     */
    void destroy();

    /**
     * Return whether {@link #destroy()} has been called on this model.
     *
     * @return true if this model has been destroyed
     */
    default boolean isDestroyed() {
        return false;
    }

    @Override
    default void close() {
        destroy();
    }

    void mountEntity(String name, Entity entity);

    void dismountEntity(String name, Entity entity);

    Collection<Entity> getPassengers(String name);

    /**
     * Get a VFX bone location
     *
     * @param name the name of the bone
     * @return the bone location
     */
    Point getVFX(String name);

    /**
     * Get a Blockbench locator's current world position, or null if there's no such locator/bone. Useful for
     * anchoring particles, projectiles, cutscene cameras, or attached entities at authored points.
     *
     * @param name the locator (or camera/bone) name
     * @return the world position, or null
     */
    Point getLocator(String name);

    /**
     * Get a Blockbench locator's or camera's current world rotation in Euler degrees (X, Y, Z),
     * or null if there is no such locator/bone.
     *
     * @param name the locator, camera, or bone name
     * @return world-space Euler rotation in degrees, or null
     */
    default @Nullable Point getLocatorRotation(String name) {
        ModelBone found = getPart(name);
        return found == null ? null : found.calculateRotation();
    }

    /**
     * Set a per-model Molang variable accessible from animation keyframes as {@code variable.<name>}
     * or {@code v.<name>}. Variable names are case-insensitive; a leading {@code v.} or {@code variable.}
     * prefix is stripped automatically.
     *
     * @param name  variable name
     * @param value finite numeric value
     */
    default void setMolangVariable(String name, double value) {}

    /**
     * Get a per-model Molang variable (defaults to {@code 0.0} if unset).
     *
     * @param name variable name
     * @return current value or {@code 0.0}
     */
    default double getMolangVariable(String name) {
        return 0.0;
    }

    /**
     * Return an unmodifiable view of this model's current Molang variables (lowercased keys without prefix).
     */
    default Map<String, Double> getMolangVariables() {
        return Map.of();
    }

    /** Transform a point authored in generated Blockbench geometry space through a bone's
     * current animation hierarchy into world space. */
    Point getBonePoint(String boneName, Point geometryPoint);

    /**
     * Number of server ticks the client-rendered visual lags behind the live server animation tick
     * ({@code > 0} in lookahead GPU mode, {@code 0} in CPU mode).
     */
    default int getVisualLagTicks() {
        return 0;
    }

    /**
     * Returns the world position of locator/bone {@code name} delayed to match what the client
     * currently renders on screen (accounting for GPU lookahead playback lag). In CPU mode this
     * is identical to {@link #getLocator(String)}.
     */
    default @Nullable Point getVisualLocator(String name) {
        return getVisualLocator(name, 0);
    }

    /**
     * Returns the world position of locator/bone {@code name} delayed by
     * {@code max(0, getVisualLagTicks() - clientInterpolationTicks)} ticks so effects that add
     * their own client-side interpolation (such as {@code 1}-tick interpolated {@code TextDisplay}
     * particles) stay phase-locked with the rendered GPU mesh.
     */
    default @Nullable Point getVisualLocator(String name, int clientInterpolationTicks) {
        return getLocator(name);
    }

    /** Visual-lag-synchronized model root position (see {@link #getVisualLocator(String, int)}). */
    default Pos getVisualPosition(int clientInterpolationTicks) {
        return getPosition();
    }

    /** Visual-lag-synchronized model global yaw in degrees (see {@link #getVisualLocator(String, int)}). */
    default double getVisualGlobalRotation(int clientInterpolationTicks) {
        return getGlobalRotation();
    }

    /** Visual-lag-synchronized model pitch in degrees (see {@link #getVisualLocator(String, int)}). */
    default double getVisualPitch(int clientInterpolationTicks) {
        return getPitch();
    }

    @ApiStatus.Internal
    ModelBone getPart(String boneName);

    /**
     * Show or hide a bone at runtime (e.g. damage states, equipment, phase changes). A hidden bone's
     * display entity is removed for all current and future viewers until shown again.
     *
     * @param boneName the bone to toggle
     * @param visible  true to show, false to hide
     */
    void setBoneVisible(String boneName, boolean visible);

    /**
     * Return whether the named bone is currently visible (false if hidden or absent).
     *
     * @param boneName bone name
     * @return true if the bone exists and is visible
     */
    default boolean isBoneVisible(String boneName) {
        ModelBone bone = getPart(boneName);
        return bone != null && bone.isVisible();
    }

    @ApiStatus.Internal
    void draw();

    /**
     * Set the model's head rotation
     *
     * @param name     name of the bone
     * @param rotation rotation of head
     */
    void setHeadRotation(String name, double rotation);

    @NotNull List<ModelBone> getParts();

    Instance getInstance();

    /**
     * The entity that owns/drives this model — the source of its position and viewers, and the entity
     * that receives hits landed on the model's hitboxes (as normal Minestom attack events). Set automatically
     * when the model is bound to a {@link ModelEntity}; null if the model is driven manually.
     *
     * @return the owning entity, or null
     */
    @Nullable Entity getOwner();

    /**
     * Set the owning entity (see {@link #getOwner()}). When a non-null owner is despawned/removed,
     * this model is automatically destroyed unless unbound first via {@code setOwner(null)}.
     *
     * @param owner the owning entity, or null to unbind
     */
    void setOwner(@Nullable Entity owner);

    @ApiStatus.Internal
    Point getOffset(String bone);

    @ApiStatus.Internal
    Point getDiff(String bone);

    @ApiStatus.Internal
    void triggerAnimationEnd(String animation, AnimationHandler.AnimationDirection direction);

    void setGlobalScale(float scale);

    /**
     * Get the current uniform global scale of the model.
     *
     * @return global scale
     */
    default float getGlobalScale() { return 1.0f; }

    /**
     * Draws the model as if this much light fell on it, whatever the light in the world.
     * Models have 15 and 15 until this is called; player models have the world's light.
     * With block light 0 and sky light 15 a model gets darker at night, but not in a cave.
     *
     * @param block light from blocks, 0 to 15
     * @param sky   light from the sky, 0 to 15
     */
    default void setBrightness(int block, int sky) {}

    /**
     * Lights the model like the world around it. All of it gets the light of one place, its position,
     * so a large model is dark when that place is. The world needs lit chunks, such as
     * {@link net.minestom.server.instance.LightingChunk}.
     */
    default void useWorldLight() {}

    /**
     * The same, but with at least this much light from blocks, so that the model can be seen at night and in caves.
     * A model drawn by the CPU then has the light of one place too, looked up when it is drawn or moves.
     *
     * @param minimum the least light from blocks, 0 to 15
     */
    default void useWorldLight(int minimum) {}

    void removeGlowing();

    void setGlowing(RGBLike color);

    void removeGlowing(Player player);

    void setGlowing(Player player, RGBLike color);

    void attachModel(GenericModel model, String boneName);

    Map<String, List<GenericModel>> getAttachedModels();

    void detachModel(GenericModel model, String boneName);

    @ApiStatus.Internal
    @Nullable BoneEntity generateRoot();

    void bindNametag(String name, Entity nametag);

    /**
     * Create a floating {@link net.minestom.server.entity.EntityType#TEXT_DISPLAY} showing {@code text} and
     * bind it to the given nametag bone — the modern replacement for attaching an armor stand. Returns the
     * created entity so you can tweak its meta (background, billboard, line width…).
     *
     * @param name the nametag bone name
     * @param text the text to show
     * @return the created text-display entity
     */
    Entity setNametag(String name, Component text);

    void unbindNametag(String name);

    @Nullable Entity getNametag(String name);

    @ApiStatus.Internal
    void addPartsAsPassengers(Player player);
}
