package ca.atlasengine.gestures;

import net.kyori.adventure.util.RGBLike;
import net.minestom.server.component.DataComponents;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.PlayerSkin;
import net.minestom.server.entity.metadata.display.ItemDisplayMeta;
import net.minestom.server.instance.Instance;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.item.component.CustomModelData;
import net.minestom.server.network.player.ResolvableProfile;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.Quaternion;
import ca.atlasengine.multipart.model_bones.BoneEntity;
import ca.atlasengine.multipart.model_bones.ModelBone;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl;
import ca.atlasengine.multipart.model_bones.ModelBoneViewable;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public class ModelBoneEmote extends ModelBoneImpl implements ModelBoneViewable {
    private static final Logger LOGGER = System.getLogger(ModelBoneEmote.class.getName());
    private static final Quaternion RIGHT_HAND_ROTATION = new Quaternion(new Vec(-90, 0, 0));
    private static final Quaternion LEFT_HAND_ROTATION = RIGHT_HAND_ROTATION;
    private static final double PLAYER_RENDER_SCALE = 15.0 / 16.0;
    private static final double HAND_PIVOT_Y_OFFSET = -0.11;
    // Generated arm-display origin to ItemInHandLayer hand origin. This is the
    // root-local residual after the pack's 15/16 scale and display-model centering.
    private static final double HAND_DISPLAY_DEPTH_CORRECTION = 0.585033;
    private static final double ITEM_POSE_ARM_X = -18.0;
    private static final double ARM_HAND_LEVER = 1.0546875;
    private static final Point RIGHT_HAND_GRIP = new Vec(
            PLAYER_RENDER_SCALE / 16.0, -PLAYER_RENDER_SCALE * 10.0 / 16.0, PLAYER_RENDER_SCALE * 2.0 / 16.0);
    private static final Point LEFT_HAND_GRIP = new Vec(
            -PLAYER_RENDER_SCALE / 16.0, -PLAYER_RENDER_SCALE * 10.0 / 16.0, PLAYER_RENDER_SCALE * 2.0 / 16.0);
    private final double verticalOffset;
    private final BoneEntity heldItemStand;
    private final Point heldItemGrip;
    private final Quaternion heldItemRotation;

    private Vec lastBodyScale;
    private float[] lastBodyRotation;
    private Pos lastBodyPos;
    private Point lastHeldTranslation;
    private float[] lastHeldRotation;
    private Pos lastHeldPos;

    public ModelBoneEmote(Point pivot, String name, Point rotation, GenericModel model, int translation, double verticalOffset, PlayerSkin skin) {
        super(pivot, name, rotation, model, 1);

        this.verticalOffset = verticalOffset;

        boolean rightArm = name.equals("RightArm");
        boolean leftArm = name.equals("LeftArm");
        this.heldItemGrip = rightArm ? RIGHT_HAND_GRIP : leftArm ? LEFT_HAND_GRIP : null;
        this.heldItemRotation = rightArm ? RIGHT_HAND_ROTATION : leftArm ? LEFT_HAND_ROTATION : null;
        // Bone display origins are moved outward to centre their generated head-item
        // cubes. Vanilla's hand pivot is still at the shoulder ModelPart origin.
        if (rightArm || leftArm) {
            this.heldItemStand = new BoneEntity(EntityType.ITEM_DISPLAY, model, name + "HeldItem");
            this.heldItemStand.spawnAtOwnPosition();
            this.heldItemStand.editEntityMeta(ItemDisplayMeta.class, meta -> {
                meta.setViewRange(10000);
                meta.setTransformationInterpolationDuration(1);
                meta.setPosRotInterpolationDuration(1);
                meta.setScale(new Vec(PLAYER_RENDER_SCALE));
                meta.setDisplayContext(rightArm
                        ? ItemDisplayMeta.DisplayContext.THIRDPERSON_RIGHT_HAND
                        : ItemDisplayMeta.DisplayContext.THIRDPERSON_LEFT_HAND);
                meta.setRightRotation(new float[]{
                        (float) heldItemRotation.x(), (float) heldItemRotation.y(),
                        (float) heldItemRotation.z(), (float) heldItemRotation.w()
                });
                meta.setItemStack(ItemStack.AIR);
            });
        } else {
            this.heldItemStand = null;
        }

        if (this.offset != null) {
            this.stand = new BoneEntity(EntityType.ITEM_DISPLAY, model, name);
            // Player parts sit at their own height, not at the model origin.
            this.stand.spawnAtOwnPosition();
            this.stand.editEntityMeta(ItemDisplayMeta.class, meta -> {
                meta.setViewRange(10000);
                meta.setTransformationInterpolationDuration(1);
                meta.setPosRotInterpolationDuration(1);
                meta.setTranslation(new Vec(0, translation, 0));
                meta.setDisplayContext(ItemDisplayMeta.DisplayContext.THIRDPERSON_RIGHT_HAND);

                meta.setItemStack(ItemStack.builder(Material.PLAYER_HEAD)
                        .set(DataComponents.PROFILE, new ResolvableProfile(skin))
                        .set(DataComponents.CUSTOM_MODEL_DATA, new CustomModelData(List.of(customModelDataFromName(name)), List.of(), List.of(), List.of()))
                        .build()
                );
            });
        }

        switch (this.name) {
            case "Head", "Body" -> this.diff = this.pivot.add(0, 0, 0);
            case "RightArm" -> this.diff = this.pivot.add(-1.17, 0, 0);
            case "LeftArm" -> this.diff = this.pivot.add(1.17, 0, 0);
            case "RightLeg" -> this.diff = this.pivot.add(-0.4446, 0, 0);
            case "LeftLeg" -> this.diff = this.pivot.add(0.4446, 0, 0);
        }
    }

    @Override
    public void setBrightnessOverride(int brightness) {
        if (stand != null) stand.editEntityMeta(ItemDisplayMeta.class, meta -> meta.setBrightnessOverride(brightness));
        if (heldItemStand != null) heldItemStand.editEntityMeta(ItemDisplayMeta.class, meta -> meta.setBrightnessOverride(brightness));
    }

    @Override
    public CompletableFuture<Void> spawn(Instance instance, Pos position) {
        var correctLocation = (180 + this.model.getGlobalRotation() + 360) % 360;
        CompletableFuture<Void> bodySpawn = super.spawn(instance, new Pos(position.x(), position.y(), position.z(), (float) correctLocation, 0));
        CompletableFuture<Void> itemSpawn = heldItemStand == null
                ? CompletableFuture.completedFuture(null)
                : heldItemStand.setInstance(instance, calculateHeldItemPosition().withYaw((float) correctLocation));
        return CompletableFuture.allOf(bodySpawn, itemSpawn).whenComplete((_, e) -> {
            if (e != null) {
                LOGGER.log(Level.ERROR, "Failed to spawn emote bone " + name, e);
            }
        });
    }

    @Override
    public void draw() {
        this.children.forEach(ModelBone::draw);
        if (this.offset == null) return;

        if (this.stand != null) {
            var scale = calculateScale();
            var position = calculatePosition().withView(0, 0);

            if (this.stand.getEntityMeta() instanceof ItemDisplayMeta meta) {
                Quaternion q = calculateVisibleRotation();
                Vec scaleVec = new Vec(
                        (float) (scale.x() * this.scale),
                        (float) (scale.y() * this.scale),
                        (float) (scale.z() * this.scale));
                float[] rot = {(float) q.x(), (float) q.y(), (float) q.z(), (float) q.w()};

                if (!scaleVec.equals(lastBodyScale) || !Arrays.equals(rot, lastBodyRotation)) {
                    meta.setNotifyAboutChanges(false);
                    meta.setTransformationInterpolationStartDelta(0);
                    // The generated player bone models already include vanilla's 15/16
                    // entity render scale. Applying it again here shrinks every bone about
                    // its own centre, opening visible seams between otherwise adjacent parts.
                    meta.setScale(scaleVec);
                    meta.setRightRotation(rot);
                    meta.setNotifyAboutChanges(true);
                    lastBodyScale = scaleVec;
                    lastBodyRotation = rot;
                }

                if (!position.equals(lastBodyPos)) {
                    this.stand.teleport(position);
                    lastBodyPos = position;
                }
            }
        }

        if (this.heldItemStand != null && this.heldItemStand.getEntityMeta() instanceof ItemDisplayMeta meta) {
            Quaternion q = calculateHeldItemRotation();
            Point translation = calculateHeldItemTranslation();
            float[] rot = {(float) q.x(), (float) q.y(), (float) q.z(), (float) q.w()};
            if (!translation.equals(lastHeldTranslation) || !Arrays.equals(rot, lastHeldRotation)) {
                meta.setNotifyAboutChanges(false);
                meta.setTransformationInterpolationStartDelta(0);
                meta.setTranslation(translation);
                meta.setLeftRotation(rot);
                meta.setNotifyAboutChanges(true);
                lastHeldTranslation = translation;
                lastHeldRotation = rot;
            }
            float yaw = (float) ((this.model.getGlobalRotation() + 360) % 360);
            Pos heldPos = calculateHeldItemPosition().withView(yaw, 0);
            if (!heldPos.equals(lastHeldPos)) {
                this.heldItemStand.teleport(heldPos);
                lastHeldPos = heldPos;
            }
        }
    }

    @Override
    public Pos calculatePosition() {
        return calculatePosition(this.offset == null ? Pos.ZERO : this.offset);
    }

    private Pos calculateHeldItemPosition() {
        // The arm display is centred around the generated head-item model's origin.
        // Vanilla's ModelPart hand pivot is 0.11 blocks below that display origin.
        Quaternion entityFacing = new Quaternion(new Vec(0, -this.model.getGlobalRotation(), 0));
        double armXDelta = Math.toRadians(nativeRotation().x() - ITEM_POSE_ARM_X);
        // The generated arm display and vanilla's hand matrix use different origins.
        // When the arm bobs around X, that origin separation becomes a depth arc.
        // Keep the correction in entity-local space so both arms and every yaw share
        // the same pivot equation instead of accumulating an animation-phase offset.
        double animatedPivotDepth = -ARM_HAND_LEVER * Math.sin(armXDelta);
        Point duplicateDisplayDepth = rotate(
                new Vec(0, 0, (HAND_DISPLAY_DEPTH_CORRECTION + animatedPivotDepth) * scale), entityFacing);
        return calculatePosition().add(duplicateDisplayDepth).add(0, HAND_PIVOT_Y_OFFSET * scale, 0);
    }

    private Point calculateHeldItemTranslation() {
        return rotate(heldItemGrip.mul(scale), calculateHeldItemGripRotation());
    }

    private Quaternion calculateHeldItemGripRotation() {
        Quaternion local = new Quaternion(nativeRotation());
        return new Quaternion(new Vec(0, 180, 0)).multiply(local);
    }

    private Quaternion calculateHeldItemRotation() {
        Quaternion local = new Quaternion(nativeRotation());
        // DisplayRenderer applies the entity yaw as R_y(-yaw). Vanilla's player root
        // is R_y(180-yaw), so metadata must contribute the invariant R_y(180):
        // R_y(-yaw) * R_y(180) * arm == R_y(180-yaw) * arm.
        // The generated Blockbench arm basis is reflected across X/Y relative to
        // ModelPart's hand basis. Apply the exact Rz(180) basis conversion between
        // the player root and arm-local rotation. This is root-local, so it remains
        // correct for every entity yaw instead of requiring per-facing adjustments.
        Quaternion playerRoot = new Quaternion(new Vec(0, 180, 0));
        Quaternion armBasis = new Quaternion(new Vec(0, 0, 180));
        return playerRoot.multiply(armBasis).multiply(local);
    }

    private static Point rotate(Point point, Quaternion rotation) {
        return rotation.transform(point);
    }

    private Pos calculatePosition(Point point) {
        Point p = calculateGlobalRotation(applyTransform(point));

        return new Pos(p.x(), p.y(), p.z())
                .div(4, 4, 4).mul(scale)
                .add(model.getPosition())
                .add(0, verticalOffset, 0)
                .add(model.getGlobalOffset());
    }

    @Override
    public Point calculateRotation() {
        return calculateVisibleRotation().toEuler();
    }

    private Quaternion calculateVisibleRotation() {
        // Stored rotations are in the authored Blockbench/display basis. Vanilla
        // ModelPart poses are converted when they enter EmoteModel.
        Quaternion q = calculateFinalAngle(new Quaternion(getPropagatedRotation()));
        Quaternion global = new Quaternion(new Vec(0, 180 - this.model.getGlobalRotation(), 0));
        return global.multiply(q);
    }

    /** Convert the display/Blockbench arm basis back to ItemInHandLayer's native basis. */
    private Point nativeRotation() {
        Point rotation = getPropagatedRotation();
        return new Vec(-rotation.x(), -rotation.y(), rotation.z());
    }

    @Override
    public Point calculateScale() {
        return Vec.ONE;
    }

    private float customModelDataFromName(String name) {
        return switch (name) {
            case "Head" -> 1;
            case "RightArm" -> 2;
            case "LeftArm" -> 3;
            case "Body" -> 4;
            case "RightLeg" -> 5;
            case "LeftLeg" -> 6;
            case "slim_right" -> 7;
            case "slim_left" -> 8;
            default -> 0;
        };
    }

    @Override
    public void setState(String state) {
        throw new UnsupportedOperationException("Cannot set state on an emote");
    }

    @Override
    public Point getPosition() {
        return calculatePosition();
    }

    @Override
    public void addViewer(Player player) {
        if (this.stand != null) this.stand.addViewer(player);
        if (this.heldItemStand != null) this.heldItemStand.addViewer(player);
    }

    @Override
    public void removeViewer(Player player) {
        if (this.stand != null) this.stand.removeViewer(player);
        if (this.heldItemStand != null) this.heldItemStand.removeViewer(player);
    }

    public void setHeldItem(ItemStack item) {
        if (this.heldItemStand == null) throw new IllegalStateException(name + " is not an arm bone");
        this.heldItemStand.editEntityMeta(ItemDisplayMeta.class, meta -> meta.setItemStack(item));
    }

    public ItemStack getHeldItem() {
        if (this.heldItemStand == null) return ItemStack.AIR;
        return ((ItemDisplayMeta) this.heldItemStand.getEntityMeta()).getItemStack();
    }

    BoneEntity getHeldItemEntity() {
        return this.heldItemStand;
    }

    @Override
    public void destroy() {
        if (this.heldItemStand != null) this.heldItemStand.remove();
        super.destroy();
    }

    @Override
    public void removeGlowing() {
        if (this.stand != null) this.stand.setGlowing(false);
    }

    @Override
    public void setGlowing(RGBLike color) {
        if (this.stand != null) {
            var meta = (ItemDisplayMeta) this.stand.getEntityMeta();
            meta.setHasGlowingEffect(true);
            if (color != null) {
                meta.setGlowColorOverride(color.red() << 16 | color.green() << 8 | color.blue());
            }
        }
    }

    @Override
    public void removeGlowing(Player player) {

    }

    @Override
    public void setGlowing(Player player, RGBLike color) {

    }

    @Override
    public void attachModel(GenericModel model) {
        throw new UnsupportedOperationException("Cannot attach a model to this bone type");
    }

    @Override
    public List<GenericModel> getAttachedModels() {
        return List.of();
    }

    @Override
    public void detachModel(GenericModel model) {
        throw new UnsupportedOperationException("Cannot detach a model from this bone type");
    }

    @Override
    public void setGlobalRotation(double yaw, double pitch) {
    }
}
