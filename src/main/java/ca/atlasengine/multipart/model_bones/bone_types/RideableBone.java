package ca.atlasengine.multipart.model_bones.bone_types;

import net.minestom.server.entity.Entity;
import ca.atlasengine.multipart.model_bones.ModelBone;

import java.util.List;

public interface RideableBone extends ModelBone {
    void addPassenger(Entity entity);
    void removePassenger(Entity entity);
    List<Entity> getPassengers();

    /** With {@code false} the seat keeps the direction it faces now when the model turns. It still moves with the model. */
    void setFollowModelRotation(boolean followModelRotation);

    /** Whether the seat turns with the model. The default is {@code true}. */
    boolean isFollowModelRotation();
}
