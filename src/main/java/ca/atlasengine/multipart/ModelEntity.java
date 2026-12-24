package ca.atlasengine.multipart;

import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.EntityCreature;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Player;
import net.minestom.server.instance.Instance;
import ca.atlasengine.multipart.animations.AnimationHandler;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import org.jetbrains.annotations.NotNull;

/**
 * A real Minestom entity that owns and drives a {@link GenericModel}. Extend this instead of hand-wiring
 * an invisible "carrier" entity to a model.
 *
 * <p>It removes the boilerplate that every WSEE mob used to repeat:
 * <ul>
 *   <li><b>viewers</b> — the model is shown to exactly the players who can see this entity (auto-synced),</li>
 *   <li><b>position</b> — the model follows this entity every tick,</li>
 *   <li><b>lifecycle</b> — the model is destroyed with this entity,</li>
 *   <li><b>hits</b> — a hit on any of the model's hitboxes arrives as a <i>normal</i> Minestom
 *       {@link net.minestom.server.event.entity.EntityAttackEvent} (and the resulting
 *       {@link net.minestom.server.event.entity.EntityDamageEvent}) /
 *       {@link net.minestom.server.event.player.PlayerEntityInteractEvent} on <b>this</b> entity
 *       (WSEE routes it via {@link GenericModel#getOwner()}); no custom events to hook.</li>
 * </ul>
 *
 * <p>The carrier entity is made invisible by default so only the model is seen. Typical usage:
 * <pre>{@code
 * var golem = new ModelEntity(Models.GemGolem.ID, instance, pos);
 * golem.animations().playRepeat("walk");
 *
 * // or as a mob class of your own:
 * public class GemGolem extends ModelEntity {
 *     public GemGolem(Instance instance, Pos pos) {
 *         super(Models.GemGolem.ID, instance, pos);
 *     }
 * }
 * // then just: node.addListener(EntityDamageEvent.class, e -> { if (e.getEntity() instanceof GemGolem g) ... });
 * }</pre>
 */
public class ModelEntity extends EntityCreature {
    private static volatile double defaultTurnSpeed = turnSpeedProperty();

    private final GenericModel model;
    private AnimationHandler animations;
    private RuntimeException animationsFailure;
    private double drawnYaw = Double.NaN, drawnPitch = Double.NaN;

    /**
     * A model at scale 1 on a {@link EntityType#ZOMBIE} carrier. The entity type only decides the
     * vanilla hitbox and attributes; the carrier itself is invisible.
     */
    public ModelEntity(@NotNull String modelId, @NotNull Instance instance, @NotNull Pos position) {
        this(EntityType.ZOMBIE, modelId, instance, position);
    }

    /** A model at the given scale on a {@link EntityType#ZOMBIE} carrier. */
    public ModelEntity(@NotNull String modelId, @NotNull Instance instance, @NotNull Pos position, float scale) {
        this(EntityType.ZOMBIE, modelId, instance, position, scale);
    }

    /**
     * A model at scale 1 on a {@link EntityType#ZOMBIE} carrier with its own {@link RenderMode},
     * for example {@link RenderMode#CPU} for a static prop.
     */
    public ModelEntity(@NotNull String modelId, @NotNull Instance instance, @NotNull Pos position,
                       @NotNull RenderMode renderMode) {
        this(EntityType.ZOMBIE, modelId, instance, position, 1.0f, renderMode);
    }

    public ModelEntity(@NotNull EntityType entityType, @NotNull GenericModel model,
                       @NotNull Instance instance, @NotNull Pos position) {
        super(entityType);
        this.model = model;
        setInvisible(true);
        if (defaultTurnSpeed > 0 && model.getTurnSpeed() == 0) model.setTurnSpeed(defaultTurnSpeed);
        model.setOwner(this);
        model.init(instance, position);
        setInstance(instance, position);
    }

    public ModelEntity(@NotNull EntityType entityType, @NotNull GenericModel model,
                       @NotNull Instance instance, @NotNull Pos position, float scale) {
        super(entityType);
        this.model = model;
        setInvisible(true);
        if (defaultTurnSpeed > 0 && model.getTurnSpeed() == 0) model.setTurnSpeed(defaultTurnSpeed);
        model.setOwner(this);
        model.init(instance, position, scale);
        setInstance(instance, position);
    }

    public ModelEntity(@NotNull EntityType entityType, @NotNull String modelId,
                       @NotNull Instance instance, @NotNull Pos position) {
        this(entityType, GenericModel.of(modelId), instance, position);
    }

    public ModelEntity(@NotNull EntityType entityType, @NotNull String modelId,
                       @NotNull Instance instance, @NotNull Pos position, float scale) {
        this(entityType, GenericModel.of(modelId), instance, position, scale);
    }

    public ModelEntity(@NotNull EntityType entityType, @NotNull String modelId,
                       @NotNull Instance instance, @NotNull Pos position, float scale,
                       @NotNull RenderMode renderMode) {
        this(entityType, configureRenderMode(GenericModel.of(modelId), renderMode), instance, position, scale);
    }

    private static GenericModel configureRenderMode(GenericModel model, RenderMode mode) {
        model.setRenderMode(mode);
        return model;
    }

    /** The model this entity drives. */
    public @NotNull GenericModel getModel() {
        return model;
    }

    /**
     * The animation handler of this entity's model. It is created on the first call and stopped
     * when the entity is removed. A model has one handler: use this or your own
     * {@code new AnimationHandlerImpl(getModel())}, not both.
     */
    public synchronized @NotNull AnimationHandler animations() {
        // A handler that could not be created (RenderMode.GPU_ONLY without GPU support for this
        // model) fails the same way every time, instead of being built again on every call.
        if (animationsFailure != null) throw animationsFailure;
        if (animations == null) {
            try {
                animations = new AnimationHandlerImpl(model);
            } catch (RuntimeException failure) {
                animationsFailure = failure;
                throw failure;
            }
        }
        return animations;
    }

    /**
     * Smooth rotation: the most the model turns per tick, in degrees. With a limit, a mob whose
     * facing snaps (an AI that picks a new target, a teleporting look) turns towards it instead
     * of jumping; 20 gives a half turn in under half a second. 0, the default, turns at once.
     * <p>
     * This is {@link GenericModel#setTurnSpeed} on this entity's model, so it applies both when
     * the model follows the entity's view and when you face the model yourself with
     * {@code getModel().setGlobalRotation(...)}. The entity's own view is never smoothed. The
     * default for new entities is {@link #setDefaultTurnSpeed}.
     */
    public void setTurnSpeed(double degreesPerTick) {
        model.setTurnSpeed(checkedTurnSpeed(degreesPerTick));
    }

    /** See {@link #setTurnSpeed}. */
    public double getTurnSpeed() {
        return model.getTurnSpeed();
    }

    /**
     * The turn speed new {@code ModelEntity}s start with. Default 0 (no smoothing); JVM property
     * {@code wsee.turnSpeed}. Existing entities keep theirs.
     */
    public static void setDefaultTurnSpeed(double degreesPerTick) {
        defaultTurnSpeed = checkedTurnSpeed(degreesPerTick);
    }

    /** See {@link #setDefaultTurnSpeed}. */
    public static double getDefaultTurnSpeed() {
        return defaultTurnSpeed;
    }

    private static double checkedTurnSpeed(double degreesPerTick) {
        if (!Double.isFinite(degreesPerTick) || degreesPerTick < 0)
            throw new IllegalArgumentException("Turn speed must be zero or a positive number of degrees per tick");
        return degreesPerTick;
    }

    private static double turnSpeedProperty() {
        return ConfigProblem.number("wsee.turnSpeed", 0, 0);
    }

    @Override
    public void updateNewViewer(@NotNull Player player) {
        super.updateNewViewer(player);
        model.addViewer(player);
    }

    @Override
    public void updateOldViewer(@NotNull Player player) {
        super.updateOldViewer(player);
        model.removeViewer(player);
    }

    @Override
    public void tick(long time) {
        super.tick(time);
        if (isRemoved()) return;
        Pos pos = getPosition();
        // With a turn speed this takes the step towards the facing set during the last tick.
        model.turn();
        // A model that carries its rotation in its transforms shows a new facing only when it
        // is drawn. An animated model is drawn every tick anyway; one that nothing draws is
        // drawn here. This comes before the entity's view is applied below, so a subclass that
        // faces the model itself after super.tick() is drawn with its own facing, and a model
        // is never drawn twice in a tick with two different facings.
        boolean undrawn = model instanceof GenericModelImpl impl ? impl.rotationUndrawn()
                : drawnYaw != model.getGlobalRotation() || drawnPitch != model.getPitch();
        if (undrawn && model.isGlobalRotationInTransform()) {
            drawnYaw = model.getGlobalRotation();
            drawnPitch = model.getPitch();
            model.draw();
        }
        model.setGlobalRotation(pos.yaw(), pos.pitch());
        model.setPosition(pos);
    }

    @Override
    public java.util.concurrent.CompletableFuture<Void> setInstance(@NotNull Instance instance, @NotNull Pos spawnPosition) {
        if (this.model instanceof GenericModelImpl impl
                && impl.getInstance() != null
                && impl.getInstance() != instance) {
            // The GPU driver goes in before this entity, and with it any viewer, enters the new
            // instance: nobody there may see the bone displays.
            return impl.setInstance(instance, spawnPosition).thenCompose(_ -> {
                if (this.animations instanceof AnimationHandlerImpl handler && !handler.isDestroyed()) {
                    handler.reinstallRenderDriver();
                } else {
                    impl.installGpuWithoutAnimations();
                }
                return super.setInstance(instance, spawnPosition);
            });
        }
        return super.setInstance(instance, spawnPosition);
    }

    @Override
    public void remove() {
        model.destroy();
        super.remove();
    }
}
