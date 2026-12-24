package ca.atlasengine.multipart.model_bones.bone_types;

import ca.atlasengine.multipart.model_bones.ModelBone;

public interface HeadBone extends ModelBone {
    /**
     * Set the rotation of the head
     *
     * @param rotation the new rotation
     */
    void setRotation(double rotation);
}
