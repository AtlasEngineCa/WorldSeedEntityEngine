package ca.atlasengine.multipart.model_bones.display_entity;

import net.kyori.adventure.util.RGBLike;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Metadata;
import net.minestom.server.entity.MetadataDef;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.metadata.display.ItemDisplayMeta;
import net.minestom.server.instance.Instance;
import net.minestom.server.item.ItemStack;
import net.minestom.server.network.packet.server.play.EntityMetaDataPacket;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.Quaternion;
import ca.atlasengine.multipart.animationpack.DisplayPose;
import ca.atlasengine.multipart.model_bones.BoneEntity;
import ca.atlasengine.multipart.model_bones.ModelBone;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl;
import ca.atlasengine.multipart.model_bones.ModelBoneViewable;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

@org.jetbrains.annotations.ApiStatus.Internal
public class ModelBonePartDisplay extends ModelBoneImpl implements ModelBoneViewable {
    private static final Logger LOGGER = System.getLogger(ModelBonePartDisplay.class.getName());
    private static final float[] IDENTITY_QUAT = {0, 0, 0, 1};
    private final List<GenericModel> attached = new ArrayList<>();
    private Entity baseStand;

    // last transform sent to the client — used to skip re-sending an unchanged bone every tick
    private Point lastTranslation;
    private Vec lastScale;
    private float[] lastRotation;
    private boolean visible = true;
    private final Set<Player> privateVisualViewers = new HashSet<>();
    private Set<? extends Player> visualViewers() {
        if (privateVisualViewers.isEmpty()) return model.getViewers();
        Set<? extends Player> all = model.getViewers();
        Set<Player> filtered = new HashSet<>(all.size());
        for (Player p : all) {
            if (!privateVisualViewers.contains(p)) filtered.add(p);
        }
        return filtered;
    }
    private void updateStandPacketSuppression() {
        if (stand instanceof BoneEntity bone) {
            bone.setVisualPacketsSuppressed(renderSuppressed || !visible);
        }
    }
    /** Internal hybrid visual replicas do not change gameplay viewers. */
    public void excludeVisualViewer(Player player) { privateVisualViewers.add(player); if(stand instanceof BoneEntity bone)bone.excludeVisualViewer(player);if(stand!=null)stand.removeViewer(player); }
    public void includeVisualViewer(Player player) { privateVisualViewers.remove(player); if(stand instanceof BoneEntity bone)bone.includeVisualViewer(player); }
    /** Current ordinary display factors, independent of prediction or supported GPU channels. */
    public DisplayPose privateVisualPose() {
        Point position=calculatePositionInternal();Point world=worldScale();
        Vec factor=new Vec(world.x()*scale,world.y()*scale,world.z()*scale);
        Quaternion rotation=worldRotation();float[] left={0,0,0,1};
        { // Private carriers always have yaw/pitch zero; bake either ordinary root mode.
            Quaternion global=model.getGlobalDisplayRotation();position=global.transform(position);
            if(factor.x()==factor.y() && factor.y()==factor.z())rotation=global.multiply(rotation);
            else left=toFloats(global);
        }
        return new DisplayPose(new Vec(position.x(),position.y(),position.z()),left,factor,toFloats(rotation));
    }
    public ItemStack privateVisualItem() {
        return visible && !renderState.equals("invisible") && items != null
                ? items.getOrDefault(renderState, ItemStack.AIR)
                : ItemStack.AIR;
    }
    private boolean renderSuppressed;
    public Entity getRootCarrier() { return baseStand; }
    private String renderState = "normal";

    public String getRenderState() { return renderState; }

    /** Hides only this visual entity; authored visibility, helper entities and viewers are preserved. */
    public void setRenderSuppressed(boolean suppressed) {
        if (renderSuppressed == suppressed) return;
        renderSuppressed = suppressed;
        if (suppressed) {
            if (stand != null) visualViewers().forEach(stand::removeViewer);
            updateStandPacketSuppression();
            if (baseStand != null) visualViewers().forEach(baseStand::removeViewer);
            if (baseStand instanceof BoneEntity bone) bone.setVisualPacketsSuppressed(true);
        } else {
            ModelBoneImpl.beginDrawFrame();
            drawVisual(); // Refresh while hidden, then include the current transform in spawn metadata.
            updateStandPacketSuppression();
            if (baseStand instanceof BoneEntity bone) bone.setVisualPacketsSuppressed(false);
            if (stand != null && visible) visualViewers().forEach(player -> { stand.addViewer(player); restoreViewerGlow(player); });
            if (baseStand != null) visualViewers().forEach(baseStand::addViewer);
            if (stand != null && visible) visualViewers().forEach(player -> RootBoneEntity.refreshModelPassengers(model, player));
        }
    }

    public boolean isRenderSuppressed() { return renderSuppressed; }
    private final Map<UUID, RGBLike> viewerGlowOverrides = new HashMap<>();
    public Map<UUID,RGBLike> getViewerGlowOverrides(){return Collections.unmodifiableMap(viewerGlowOverrides);}
    public boolean hasViewerGlowOverrides() { return !viewerGlowOverrides.isEmpty(); }
    /** Renderers cache what they derive from glow, visibility and render state until this is called. */
    private void appearanceChanged() {
        if (model instanceof ca.atlasengine.multipart.GenericModelImpl impl) impl.invalidateAppearance();
    }
    private void restoreViewerGlow(Player player) {
        if (!viewerGlowOverrides.containsKey(player.getUuid())) return;
        RGBLike color = viewerGlowOverrides.get(player.getUuid());
        if (color == null) removeGlowing(player); else setGlowing(player,color);
    }
    private float[] lastLeftRotation;

    public ModelBonePartDisplay(Point pivot, String name, Point rotation, GenericModel model, float scale) {
        super(pivot, name, rotation, model, scale);

        if (this.offset != null) {
            this.stand = new BoneEntity(EntityType.ITEM_DISPLAY, model, name);

            var itemMeta = (ItemDisplayMeta) this.stand.getEntityMeta();

            itemMeta.setScale(new Vec(scale, scale, scale));
            itemMeta.setDisplayContext(ItemDisplayMeta.DisplayContext.FIXED);
            // Animation targets arrive at 20 Hz. Two-tick interpolation is interrupted every
            // tick, accumulating pose lag and amplifying the gap between a rotating parent
            // joint and its independently translated child. Finish each segment in one tick.
            // Explicit caller/handoff durations remain authoritative.
            itemMeta.setTransformationInterpolationDuration(1);
            itemMeta.setPosRotInterpolationDuration(2);
            itemMeta.setViewRange(1000);
            // Large multipart models often shade nearly black because every display samples light
            // only at its tiny carrier/root position, even when the visible bone is many blocks
            // away. Full display brightness preserves the authored texture instead of turning the
            // entire model into a silhouette. GenericModel.setBrightness and useWorldLight change it.
            itemMeta.setBrightness(15, 15);
        }
    }

    @Override
    public void setBrightnessOverride(int brightness) {
        if (stand != null) ((ItemDisplayMeta) stand.getEntityMeta()).setBrightnessOverride(brightness);
    }

    @Override
    public void addViewer(Player player) {
        if(privateVisualViewers.contains(player))return;
        if (this.stand != null && this.visible && !renderSuppressed) { this.stand.addViewer(player); restoreViewerGlow(player); }
        if (this.baseStand != null && !renderSuppressed) this.baseStand.addViewer(player);
        this.attached.forEach(model -> model.addViewer(player));
    }

    @Override
    public boolean isVisible() {
        return this.visible;
    }

    @Override
    public void setVisible(boolean visible) {
        if (this.visible != visible) appearanceChanged();
        if (this.visible == visible || this.stand == null) {
            this.visible = visible;
            updateStandPacketSuppression();
            return;
        }
        this.visible = visible;
        updateStandPacketSuppression();
        if (visible && !renderSuppressed) {
            ModelBoneImpl.beginDrawFrame();
            drawVisual();
        }
        for (Player viewer : this.visualViewers()) {
            if (visible && !renderSuppressed) {
                this.stand.addViewer(viewer);
                RootBoneEntity.refreshModelPassengers(model, viewer);
                restoreViewerGlow(viewer);
            } else {
                this.stand.removeViewer(viewer);
            }
        }
    }

    @Override
    public void removeGlowing() {
        appearanceChanged();
        if (this.stand != null) {
            var meta = (ItemDisplayMeta) this.stand.getEntityMeta();
            meta.setHasGlowingEffect(false);
        }

        this.attached.forEach(GenericModel::removeGlowing);
    }

    @Override
    public void setGlowing(RGBLike color) {
        appearanceChanged();
        if (this.stand != null) {
            var meta = (ItemDisplayMeta) this.stand.getEntityMeta();
            meta.setHasGlowingEffect(true);
            meta.setGlowColorOverride(rgb(color));
        }

        this.attached.forEach(model -> model.setGlowing(color));
    }

    @Override
    public void removeGlowing(Player player) {
        appearanceChanged();
        if (stand != null && stand.getEntityMeta().isHasGlowingEffect()) viewerGlowOverrides.put(player.getUuid(),null);
        else viewerGlowOverrides.remove(player.getUuid());
        if (this.stand == null || renderSuppressed) {this.attached.forEach(model -> model.removeGlowing(player));return;}

        sendViewerGlow(player, false, -1);
        this.attached.forEach(model -> model.removeGlowing(player));
    }

    @Override
    public void setGlowing(Player player, RGBLike color) {
        appearanceChanged();
        viewerGlowOverrides.put(player.getUuid(),color);
        if (this.stand == null || renderSuppressed) {this.attached.forEach(model -> model.setGlowing(player,color));return;}

        sendViewerGlow(player, true, rgb(color));
        this.attached.forEach(model -> model.setGlowing(player, color));
    }

    /** Sends one viewer a copy of the stand's metadata with only the glowing flag and glow color replaced. */
    private void sendViewerGlow(Player player, boolean glowing, int glowColor) {
        int flagsIndex = MetadataDef.ENTITY_FLAGS.index();
        int glowColorIndex = MetadataDef.Display.GLOW_COLOR_OVERRIDE.index();
        Map<Integer, Metadata.Entry<?>> oldEntries = this.stand.getMetadataPacket().entries();
        byte previousFlags = oldEntries.containsKey(flagsIndex)
                ? (byte) oldEntries.get(flagsIndex).value()
                : 0;

        Map<Integer, Metadata.Entry<?>> entries = new HashMap<>(oldEntries);
        entries.put(flagsIndex, Metadata.Byte((byte) (glowing ? previousFlags | 0x40 : previousFlags & ~0x40)));
        entries.put(glowColorIndex, Metadata.VarInt(glowColor));

        player.sendPacket(new EntityMetaDataPacket(this.stand.getEntityId(), entries));
    }

    private static int rgb(RGBLike color) {
        return color.red() << 16 | color.green() << 8 | color.blue();
    }

    private static float[] toFloats(Quaternion q) {
        return new float[]{(float) q.x(), (float) q.y(), (float) q.z(), (float) q.w()};
    }

    @Override
    public void attachModel(GenericModel model) {
        attached.add(model);
        if (this.model instanceof ca.atlasengine.multipart.GenericModelImpl impl) impl.displayAttachmentChanged(1);
    }

    @Override
    public List<GenericModel> getAttachedModels() {
        return attached;
    }

    @Override
    public void detachModel(GenericModel model) {
        if (attached.remove(model) && this.model instanceof ca.atlasengine.multipart.GenericModelImpl impl) impl.displayAttachmentChanged(-1);
    }

    @Override
    public void setGlobalRotation(double yaw, double pitch) {
        if (model.isGlobalRotationInTransform()) return;
        if (this.stand != null) {
            var correctYaw = Pos.fixYaw((float) (180 + yaw));
            var correctPitch = Pos.fixPitch((float) pitch);
            this.stand.setView(correctYaw, correctPitch);
        }
    }

    @Override
    public void removeViewer(Player player) {
        privateVisualViewers.remove(player);
        if (viewerGlowOverrides.containsKey(player.getUuid())) appearanceChanged();
        viewerGlowOverrides.remove(player.getUuid());
        if (this.stand instanceof BoneEntity bone) bone.includeVisualViewer(player);
        if (this.stand != null) this.stand.removeViewer(player);
        if (this.baseStand != null) this.baseStand.removeViewer(player);
        this.attached.forEach(model -> model.removeViewer(player));
    }

    @Override
    public void destroy() {
        super.destroy();
        privateVisualViewers.clear();
        viewerGlowOverrides.clear();
        if (!attached.isEmpty() && this.model instanceof ca.atlasengine.multipart.GenericModelImpl impl) impl.displayAttachmentChanged(-attached.size());
        attached.clear();
        if (this.baseStand != null) {
            this.baseStand.remove();
        }
    }

    @Override
    public Pos calculatePosition() {
        Pos pos = model.getPosition();
        return new Pos(pos.x(), pos.y(), pos.z());
    }

    private Pos calculatePositionInternal() {
        if (this.offset == null) return Pos.ZERO;
        Point p = applyTransform(this.offset);
        return new Pos(p.x() / 4.0 * scale, p.y() / 4.0 * scale, p.z() / 4.0 * scale);
    }

    @Override
    public Point calculateRotation() {
        Quaternion q = calculateFinalAngle(new Quaternion(getPropagatedRotation()));
        return q.toEuler();
    }

    @Override
    public Point calculateScale() {
        return calculateFinalScale(getPropagatedScale());
    }

    @Override
    public void teleport(Point position) {
        // Model roots move every tick. A teleport emits an absolute position sync, which makes
        // passenger displays visibly snap between server ticks. Let Minestom choose relative
        // movement packets instead so the vanilla client's entity interpolation can do its job.
        if (this.baseStand != null) {
            this.baseStand.refreshPosition(new Pos(position.x(), position.y(), position.z()), true);
        }
    }

    public void draw() {
        this.children.forEach(ModelBone::draw);
        if (offset != null && !attached.isEmpty()) {
            Point attachmentPosition = getPosition();
            Quaternion angle = worldRotation();
            double childYaw = -angle.toEuler().y() + model.getGlobalRotation();
            Pos livePos = new Pos(attachmentPosition.x(), attachmentPosition.y(), attachmentPosition.z());
            int parentLag = model.getVisualLagTicks();
            GenericModelImpl parentImpl = model instanceof GenericModelImpl impl ? impl : null;
            for (GenericModel child : attached) {
                Pos childPos = livePos;
                double effectiveYaw = childYaw;
                int lagDiff = parentLag - child.getVisualLagTicks();
                if (lagDiff > 0 && parentImpl != null) {
                    // A CPU child (1-tick ItemDisplay interpolation) attached to a GPU parent
                    // (e.g. 3-tick playback lag) must follow the parent's delayed visual pose so
                    // weapons/props do not lead the parent's hand in fast motion.
                    GenericModelImpl.AttachmentPose delayed = parentImpl.getVisualAttachmentPose(this.name, Math.max(0, lagDiff - 1));
                    if (delayed != null) {
                        childPos = delayed.position();
                        effectiveYaw = delayed.yaw();
                    }
                }
                child.setPosition(childPos);
                child.setGlobalRotation(effectiveYaw);
                child.draw();
            }
        }
        drawVisual();
    }

    private void drawVisual() {
        if (renderSuppressed || !visible) return;
        if (this.offset == null) return;

        if (this.stand != null) {
            Point position = calculatePositionInternal();
            var scale = worldScale(); // memoized; == calculateScale()

            if (this.stand.getEntityMeta() instanceof ItemDisplayMeta meta) {
                Quaternion q = worldRotation(); // memoized; == calculateFinalAngle(new Quaternion(getPropagatedRotation()))
                float sx = (float) (scale.x() * this.scale);
                float sy = (float) (scale.y() * this.scale);
                float sz = (float) (scale.z() * this.scale);

                Quaternion rightQ = q;
                Quaternion leftQ = null;
                boolean identityLeft = false;
                if (model.isGlobalRotationInTransform()) {
                    // DisplayRenderer applies Ry(-entityYaw) * Rx(entityPitch) before T * S * R.
                    // Move that orientation into T and the LEFT quaternion, preserving scale order.
                    Quaternion global = model.getGlobalDisplayRotation();
                    if (sx == sy && sy == sz) {
                        // Uniform scale commutes with rotation: reuse the existing quaternion field.
                        rightQ = global.multiply(q);
                        identityLeft = true;
                    } else {
                        leftQ = global;
                    }
                    position = global.transform(position);
                }
                // Compare the representation that actually reaches the client, not double noise.
                float tx = (float) position.x();
                float ty = (float) position.y();
                float tz = (float) position.z();

                float rx = (float) rightQ.x(), ry = (float) rightQ.y(), rz = (float) rightQ.z(), rw = (float) rightQ.w();
                boolean translationUnchanged = this.lastTranslation != null
                        && this.lastTranslation.x() == tx && this.lastTranslation.y() == ty && this.lastTranslation.z() == tz;
                boolean scaleUnchanged = this.lastScale != null
                        && this.lastScale.x() == sx && this.lastScale.y() == sy && this.lastScale.z() == sz;
                boolean rotationUnchanged = this.lastRotation != null
                        && this.lastRotation[0] == rx && this.lastRotation[1] == ry
                        && this.lastRotation[2] == rz && this.lastRotation[3] == rw;
                boolean leftUnchanged;
                if (identityLeft) {
                    leftUnchanged = this.lastLeftRotation != null
                            && this.lastLeftRotation[0] == 0f && this.lastLeftRotation[1] == 0f
                            && this.lastLeftRotation[2] == 0f && this.lastLeftRotation[3] == 1f;
                } else if (leftQ != null) {
                    leftUnchanged = this.lastLeftRotation != null
                            && this.lastLeftRotation[0] == (float) leftQ.x()
                            && this.lastLeftRotation[1] == (float) leftQ.y()
                            && this.lastLeftRotation[2] == (float) leftQ.z()
                            && this.lastLeftRotation[3] == (float) leftQ.w();
                } else {
                    leftUnchanged = this.lastLeftRotation == null;
                }

                // Only send a metadata packet when this bone's transform actually changed. A static
                // bone (or one holding a keyframe) otherwise re-sends an identical packet to every
                // viewer every tick; the client already holds the last transform.
                if (!translationUnchanged || !scaleUnchanged || !rotationUnchanged || !leftUnchanged) {
                    Pos translation = new Pos(tx, ty, tz);
                    Vec scaleVec = new Vec(sx, sy, sz);
                    float[] rotation = new float[]{rx, ry, rz, rw};
                    float[] leftRotation = identityLeft ? IDENTITY_QUAT : (leftQ != null ? toFloats(leftQ) : null);

                    meta.setNotifyAboutChanges(false);
                    meta.setTransformationInterpolationStartDelta(0);
                    meta.setScale(scaleVec);
                    meta.setRightRotation(rotation);
                    meta.setTranslation(translation);
                    if (leftRotation != null && !leftUnchanged)
                        meta.setLeftRotation(leftRotation);
                    meta.setNotifyAboutChanges(true);
                    this.lastTranslation = translation;
                    this.lastScale = scaleVec;
                    this.lastRotation = rotation;
                    this.lastLeftRotation = leftRotation;
                }
            }
        }
    }

    @Override
    public CompletableFuture<Void> spawn(Instance instance, Pos position) {
        var correctLocation = model.isGlobalRotationInTransform() ? 0 : (180 + this.model.getGlobalRotation() + 360) % 360;
        Pos spawnPos = new Pos(position.x(), position.y(), position.z(), (float) correctLocation, 0);
        return super.spawn(instance, spawnPos).thenCompose(_ -> {
            if (!(this.getParent() instanceof ModelBonePartDisplay)) {
                this.baseStand = model.generateRoot();
                if (this.baseStand != null) {
                    return this.baseStand.setInstance(instance, position);
                }
            }
            return CompletableFuture.completedFuture(null);
        }).whenComplete((_, e) -> {
            if (e != null) {
                LOGGER.log(Level.ERROR, "Failed to spawn display bone " + name, e);
            }
        });
    }

    @Override
    public CompletableFuture<Void> moveToInstance(Instance instance, Pos position) {
        var correctLocation = model.isGlobalRotationInTransform() ? 0 : (180 + this.model.getGlobalRotation() + 360) % 360;
        Pos spawnPos = new Pos(position.x(), position.y(), position.z(), (float) correctLocation, 0);
        CompletableFuture<Void> standMove = (this.offset != null && this.stand != null)
                ? this.stand.setInstance(instance, spawnPos)
                : CompletableFuture.completedFuture(null);
        return standMove.thenCompose(_ -> {
            if (this.baseStand != null) {
                return this.baseStand.setInstance(instance, position);
            }
            return CompletableFuture.completedFuture(null);
        });
    }

    @Override
    public void setState(String state) {
        if (!state.equals(this.renderState)) appearanceChanged();
        this.renderState = state;
        if (this.stand != null && this.stand.getEntityMeta() instanceof ItemDisplayMeta meta) {
            if (state.equals("invisible")) {
                meta.setItemStack(ItemStack.AIR);
                return;
            }

            if (this.items == null) return;
            var item = this.items.get(state);
            if (item != null) {
                meta.setItemStack(item);
            }
        }
    }

    @Override
    public Point getPosition() {
        // Item-display passengers inherit the root stand's global yaw. Locator consumers
        // (projectiles, particles, bone hit detection) need the same world-space rotation;
        // returning the unrotated local translation made gameplay bones disagree with visuals.
        return calculateGlobalRotation(calculatePositionInternal()).add(model.getPosition());
    }
}
