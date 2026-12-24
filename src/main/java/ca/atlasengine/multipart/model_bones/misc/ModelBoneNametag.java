package ca.atlasengine.multipart.model_bones.misc;

import net.kyori.adventure.util.RGBLike;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.Player;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.model_bones.ModelBone;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl;
import ca.atlasengine.multipart.model_bones.bone_types.NametagBone;

import java.util.List;

@org.jetbrains.annotations.ApiStatus.Internal
public class ModelBoneNametag extends ModelBoneImpl implements NametagBone {
    private Entity bound;
    private Pos lastBoundPos;

    public ModelBoneNametag(Point pivot, String name, Point rotation, GenericModel model, float scale) {
        super(pivot, name, rotation, model, scale);
    }

    @Override
    public void addViewer(Player player) {
        if (this.bound != null) this.bound.addViewer(player);
    }

    @Override
    public void removeViewer(Player player) {
        if (this.bound != null) this.bound.removeViewer(player);
    }

    @Override
    public void removeGlowing() {
    }

    @Override
    public void setGlowing(RGBLike color) {
    }

    @Override
    public void removeGlowing(Player player) {
    }

    @Override
    public void setGlowing(Player player, RGBLike color) {
    }

    @Override
    public void attachModel(GenericModel model) {
        throw new UnsupportedOperationException("Cannot attach a model to a nametag");
    }

    @Override
    public List<GenericModel> getAttachedModels() {
        return List.of();
    }

    @Override
    public void detachModel(GenericModel model) {
        throw new UnsupportedOperationException("Cannot detach a model from a nametag");
    }

    @Override
    public void setGlobalRotation(double yaw, double pitch) {
    }

    @Override
    public void setState(String state) {
    }

    @Override
    public Point getPosition() {
        return calculatePosition();
    }

    public void bind(Entity entity) {
        this.bound = entity;
        this.lastBoundPos = null;
        if (entity != null) {
            model.getViewers().forEach(entity::addViewer);
        }
    }

    public void draw() {
        this.children.forEach(ModelBone::draw);
        if (this.offset == null || bound == null) return;
        Pos target = calculatePosition();
        if (!target.equals(lastBoundPos)) {
            bound.teleport(target);
            lastBoundPos = target;
        }
    }

    @Override
    public Pos calculatePosition() {
        if (this.offset == null) return Pos.ZERO;

        Point p = this.offset;
        p = applyTransform(p);
        p = calculateGlobalRotation(p);

        return new Pos(p.x(), p.y(), p.z())
                .div(4, 4, 4).mul(scale)
                .add(model.getPosition())
                .add(model.getGlobalOffset());
    }

    @Override
    public void destroy() {
        super.destroy();
        if (this.bound != null) {
            this.bound.remove();
            this.bound = null;
            this.lastBoundPos = null;
        }
    }

    @Override
    public Point calculateRotation() {
        return Vec.ZERO;
    }

    @Override
    public Point calculateScale() {
        return Vec.ZERO;
    }

    @Override
    public void unbind() {
        this.bound = null;
    }

    @Override
    public Entity getNametag() {
        return this.bound;
    }
}
