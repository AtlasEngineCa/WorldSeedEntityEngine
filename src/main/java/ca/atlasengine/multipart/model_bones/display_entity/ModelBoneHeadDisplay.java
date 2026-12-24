package ca.atlasengine.multipart.model_bones.display_entity;

import net.minestom.server.coordinate.Point;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.model_bones.ModelBoneViewable;
import ca.atlasengine.multipart.model_bones.bone_types.HeadBone;

@org.jetbrains.annotations.ApiStatus.Internal
public class ModelBoneHeadDisplay extends ModelBonePartDisplay implements ModelBoneViewable, HeadBone {
    private double headRotation;

    public ModelBoneHeadDisplay(Point pivot, String name, Point rotation, GenericModel model, float scale) {
        super(pivot, name, rotation, model, scale);
    }

    @Override
    public Point getPropagatedRotation() {
        return super.getPropagatedRotation().add(0, this.headRotation, 0);
    }

    public double getHeadRotation() { return headRotation; }

    public void setRotation(double rotation) {
        if (this.headRotation != rotation) invalidateProceduralPose();
        this.headRotation = rotation;
    }
}
