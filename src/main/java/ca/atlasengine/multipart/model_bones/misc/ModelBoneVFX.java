package ca.atlasengine.multipart.model_bones.misc;

import net.kyori.adventure.util.RGBLike;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Player;
import net.minestom.server.instance.Instance;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl;
import ca.atlasengine.multipart.model_bones.bone_types.VFXBone;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

@org.jetbrains.annotations.ApiStatus.Internal
public class ModelBoneVFX extends ModelBoneImpl implements VFXBone {
    private final List<GenericModel> attached = new ArrayList<>();
    private Pos position = Pos.ZERO;

    public ModelBoneVFX(Point pivot, String name, Point rotation, GenericModel model, float scale) {
        super(pivot, name, rotation, model, scale);
    }

    @Override
    public void attachModel(GenericModel model) {
        attached.add(model);
    }

    @Override
    public List<GenericModel> getAttachedModels() {
        return attached;
    }

    @Override
    public void detachModel(GenericModel model) {
        attached.remove(model);
    }

    @Override
    public void setGlobalRotation(double yaw, double pitch) {

    }

    public Point getPosition() {
        return calculatePosition();
    }

    @Override
    public void setState(String state) {
    }

    @Override
    public CompletableFuture<Void> spawn(Instance instance, Pos position) {
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public Pos calculatePosition() {
        Point p = this.offset != null ? this.offset : this.pivot;
        if (p == null) return Pos.ZERO;

        p = applyTransform(p);
        p = calculateGlobalRotation(p);

        Pos endPos = new Pos(p.x(), p.y(), p.z());

        return endPos
                .div(4, 4, 4).mul(scale)
                .add(model.getPosition());
    }

    @Override
    public Point calculateRotation() {
        return worldRotation().toEuler();
    }

    @Override
    public Point calculateScale() {
        return Vec.ZERO;
    }

    public void draw() {
        if (!this.children.isEmpty()) {
            for (int i = 0, n = this.children.size(); i < n; i++) {
                this.children.get(i).draw();
            }
        }
        if (this.attached.isEmpty() || (this.offset == null && this.pivot == null)) return;

        this.position = calculatePosition();

        for (int i = 0, n = this.attached.size(); i < n; i++) {
            GenericModel model = this.attached.get(i);
            model.setPosition(this.position);
            model.setGlobalRotation(this.model.getGlobalRotation());
            model.draw();
        }
    }

    @Override
    public void destroy() {
        super.destroy();
        this.attached.clear();
    }

    @Override
    public void addViewer(Player player) {
        this.attached.forEach(model -> model.addViewer(player));
    }

    @Override
    public void removeViewer(Player player) {
        this.attached.forEach(model -> model.removeViewer(player));
    }

    @Override
    public void removeGlowing() {
        this.attached.forEach(GenericModel::removeGlowing);
    }

    @Override
    public void setGlowing(RGBLike color) {
        this.attached.forEach(model -> model.setGlowing(color));
    }

    @Override
    public void removeGlowing(Player player) {
        this.attached.forEach(model -> model.removeGlowing(player));
    }

    @Override
    public void setGlowing(Player player, RGBLike color) {
        this.attached.forEach(model -> model.setGlowing(player, color));
    }

}
