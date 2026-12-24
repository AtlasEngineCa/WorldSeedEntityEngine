package ca.atlasengine.multipart.model_bones.bone_types;

import net.minestom.server.entity.Entity;
import ca.atlasengine.multipart.model_bones.ModelBone;

public interface NametagBone extends ModelBone {
    void bind(Entity nametag);
    void unbind();
    Entity getNametag();
}