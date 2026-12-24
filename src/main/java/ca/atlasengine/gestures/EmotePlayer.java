package ca.atlasengine.gestures;

import com.google.gson.JsonObject;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.*;
import net.minestom.server.entity.attribute.Attribute;
import net.minestom.server.event.entity.EntityDamageEvent;
import net.minestom.server.instance.Instance;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.component.SwingAnimation;
import ca.atlasengine.multipart.animations.AnimationHandler;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.ModelEntity;
import org.jetbrains.annotations.NotNull;

import java.util.Map;
import java.util.EnumMap;

/**
 * A transparent Minestom living entity backed by WSEE's vanilla player model.
 *
 * <p>Use ordinary Minestom entity APIs for movement, facing and equipment. In
 * particular, {@link #setItemInMainHand(ItemStack)} and
 * {@link #setItemInOffHand(ItemStack)} update the rendered hands without exposing
 * equipment on the invisible carrier. WSEE-specific animations remain available
 * through {@link #getAnimationHandler()} and {@link #getModel()}.</p>
 */
public class EmotePlayer extends ModelEntity {

    private final EmoteModel model;
    private final AnimationHandler animationHandler;
    private int emoteIndex = 0;
    private final VanillaPlayerAnimationState vanillaAnimationState = new VanillaPlayerAnimationState();
    private boolean vanillaAnimationsEnabled = true;
    private final Map<EquipmentSlot, ItemStack> visualEquipment = new EnumMap<>(EquipmentSlot.class);
    private Pos lastTickPosition;

    public EmotePlayer(Instance instance, Pos pos, PlayerSkin skin, EntityType entityType) {
        this(new EmoteModel(skin), instance, pos, entityType);
    }

    private EmotePlayer(EmoteModel model, Instance instance, Pos pos, EntityType entityType) {
        super(entityType, model, instance, pos);
        this.model = model;
        this.lastTickPosition = pos;

        setBoundingBox(0.8, 1.8, 0.8);
        this.getAttribute(Attribute.MOVEMENT_SPEED).setBaseValue(0.1f);

        this.animationHandler = new AnimationHandlerImpl(model) {
            @Override
            protected void loadDefaultAnimations() {
            }
        };

        // Hits on the emote model surface as normal Minestom events; keep the emote itself invulnerable.
        this.eventNode().addListener(EntityDamageEvent.class, event -> event.setCancelled(true));

        this.model.setGlobalRotation(pos.yaw(), 0);
        this.model.draw();
    }

    public EmotePlayer(Instance instance, Pos pos, PlayerSkin skin) {
        this(instance, pos, skin, EntityType.ZOMBIE);
    }

    /**
     * Loads the emotes into the animation handler
     *
     * @param emotes Map containing the emote name, and emote data
     */
    public void loadEmotes(Map<String, JsonObject> emotes) {
        for (Map.Entry<String, JsonObject> entry : emotes.entrySet()) {
            this.animationHandler.registerAnimation(entry.getKey(), entry.getValue(), emoteIndex);
            emoteIndex++;
        }
    }

    @Override
    public void tick(long time) {
        Pos previousPosition = this.lastTickPosition != null ? this.lastTickPosition : this.getPosition();
        super.tick(time);
        if (isRemoved()) return;
        Pos newPosition = this.getPosition();
        this.lastTickPosition = newPosition;
        // Humanoid body stays upright (global pitch 0); head pitch is driven via VanillaPlayerPose.
        model.setGlobalRotation(newPosition.yaw(), 0);
        if (vanillaAnimationsEnabled) {
            vanillaAnimationState.setAgeInTicks(vanillaAnimationState.ageInTicks() + 1);
            vanillaAnimationState.setHeadYaw(0);
            vanillaAnimationState.setHeadPitch(newPosition.pitch());
            // Minecraft LivingEntity#updateWalkAnimation / WalkAnimationState#update:
            // measure this tick's horizontal displacement, smooth toward it by 0.4,
            // then advance the phase by the smoothed speed.
            float targetSpeed = (float) Math.min(1.0,
                    Math.hypot(newPosition.x() - previousPosition.x(), newPosition.z() - previousPosition.z()) * 4.0);
            float walkSpeed = vanillaAnimationState.walkAnimationSpeed();
            walkSpeed += (targetSpeed - walkSpeed) * 0.4f;
            vanillaAnimationState.setWalkAnimationSpeed(walkSpeed);
            vanillaAnimationState.setWalkAnimationPos(vanillaAnimationState.walkAnimationPos() + walkSpeed);
            if (vanillaAnimationState.attackTime() > 0) {
                float nextAttack = vanillaAnimationState.attackTime() + (1.0f / 6.0f);
                vanillaAnimationState.setAttackTime(nextAttack >= 1.0f ? 0.0f : nextAttack);
            }
            model.applyVanillaPose(vanillaAnimationState);
        }
    }

    public VanillaPlayerAnimationState vanillaAnimationState() {
        return vanillaAnimationState;
    }

    public void setVanillaAnimationsEnabled(boolean enabled) {
        this.vanillaAnimationsEnabled = enabled;
        if (enabled) model.applyVanillaPose(vanillaAnimationState);
        else model.clearVanillaPose();
    }

    public boolean vanillaAnimationsEnabled() {
        return vanillaAnimationsEnabled;
    }

    /** Apply the current vanilla animation inputs immediately without advancing their clock. */
    public void applyVanillaAnimationState() {
        model.applyVanillaPose(vanillaAnimationState);
    }

    @Override
    public void swingHand(PlayerHand hand, SwingAnimation animation) {
        super.swingHand(hand, animation);
        vanillaAnimationState.setAttackArm(hand == PlayerHand.MAIN
                ? VanillaPlayerAnimationState.AttackArm.RIGHT
                : VanillaPlayerAnimationState.AttackArm.LEFT);
        vanillaAnimationState.setAttackTime(1.0f / 6.0f);
    }

    public void setRotation(float yaw) {
        Pos position = getPosition().withYaw(yaw);
        teleport(position);
        model.setGlobalRotation(yaw, 0);
    }

    /**
     * Set the item rendered in this emote player's right (main) hand. The item follows all
     * translations and rotations applied to the right arm.
     *
     * @param item item to render, or {@link ItemStack#AIR} to clear the hand
     */
    public void setMainHandItem(@NotNull ItemStack item) {
        setItemInMainHand(item);
    }

    /** @return the item currently rendered in the right (main) hand */
    public @NotNull ItemStack getMainHandItem() {
        return getItemInMainHand();
    }

    /**
     * Set the item rendered in this emote player's left (off) hand. The item follows all
     * translations and rotations applied to the left arm.
     *
     * @param item item to render, or {@link ItemStack#AIR} to clear the hand
     */
    public void setOffHandItem(@NotNull ItemStack item) {
        setItemInOffHand(item);
    }

    /** @return the item currently rendered in the left (off) hand */
    public @NotNull ItemStack getOffHandItem() {
        return getItemInOffHand();
    }

    /** Clear both rendered hand items. */
    public void clearHandItems() {
        setMainHandItem(ItemStack.AIR);
        setOffHandItem(ItemStack.AIR);
    }

    @Override
    public @NotNull ItemStack getEquipment(@NotNull EquipmentSlot slot) {
        // ModelEntity attaches the carrier to its instance from its super constructor.
        // That can make Minestom request an equipment packet before this subclass's
        // field initializers have run. Treat that brief construction window as empty.
        Map<EquipmentSlot, ItemStack> equipment = visualEquipment;
        return equipment == null ? ItemStack.AIR : equipment.getOrDefault(slot, ItemStack.AIR);
    }

    @Override
    public void setEquipment(@NotNull EquipmentSlot slot, @NotNull ItemStack item) {
        if (visualEquipment == null) return;
        if (item.isAir()) visualEquipment.remove(slot);
        else visualEquipment.put(slot, item);
        switch (slot) {
            case MAIN_HAND -> {
                model.setMainHandItem(item);
                vanillaAnimationState.setRightArmPose(heldArmPose(item));
            }
            case OFF_HAND -> {
                model.setOffHandItem(item);
                vanillaAnimationState.setLeftArmPose(heldArmPose(item));
            }
            default -> { }
        }
        if (vanillaAnimationsEnabled) {
            model.applyVanillaPose(vanillaAnimationState);
        }
    }

    private static VanillaPlayerAnimationState.ArmPose heldArmPose(ItemStack item) {
        return item.isAir()
                ? VanillaPlayerAnimationState.ArmPose.EMPTY
                : VanillaPlayerAnimationState.ArmPose.ITEM;
    }

    @Override
    public @NotNull EmoteModel getModel() {
        return model;
    }

    public @NotNull AnimationHandler getAnimationHandler() {
        return animationHandler;
    }

    /** The same handler as {@link #getAnimationHandler()}. */
    @Override
    public @NotNull AnimationHandler animations() {
        return animationHandler;
    }

    @Override
    public void remove() {
        animationHandler.destroy();
        super.remove();
    }
}
