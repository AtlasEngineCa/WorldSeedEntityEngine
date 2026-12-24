package ca.atlasengine.multipart.model_bones;

import net.kyori.adventure.util.RGBLike;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Player;
import net.minestom.server.instance.Instance;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.Quaternion;
import ca.atlasengine.multipart.animations.BoneAnimation;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;

@ApiStatus.Internal
public interface ModelBone {
    CompletableFuture<Void> spawn(Instance instance, Pos position);

    /** Transfers an already-spawned bone's entities to another instance without recreating carriers. */
    default CompletableFuture<Void> moveToInstance(Instance instance, Pos position) {
        return spawn(instance, position);
    }

    Point applyTransform(Point p);

    void draw();

    void destroy();

    void setState(String state);

    String getName();

    BoneEntity getEntity();

    Point getOffset();

    Point getPosition();

    ModelBone getParent();

    void setParent(ModelBone parent);

    Point getPropagatedRotation();

    Point getPropagatedScale();

    Point calculateScale();

    Pos calculatePosition();

    Point calculateRotation(Point p, Point rotation, Point pivot);

    Point calculateScale(Point p, Point scale, Point pivot);

    Point calculateRotation();

    Point calculateFinalScale(Point p);

    Quaternion calculateFinalAngle(Quaternion q);

    void addChild(ModelBone child);

    void addAnimation(BoneAnimation animation);

    /** Release a retired channel. Custom bones should override to release stored references. */
    default void removeAnimation(BoneAnimation animation) {}


    void addViewer(Player player);

    void removeViewer(Player player);

    void setGlobalScale(float scale);

    /** The light on this bone's displays, as in their metadata: block and sky light, or -1 for the world's. */
    default void setBrightnessOverride(int brightness) {}

    void removeGlowing();

    void setGlowing(RGBLike color);

    void removeGlowing(Player player);

    void setGlowing(Player player, RGBLike color);

    void attachModel(GenericModel model);

    List<GenericModel> getAttachedModels();

    void detachModel(GenericModel model);

    void setGlobalRotation(double yaw, double pitch);

    default void teleport(Point position) {}

    /** Show or hide this bone at runtime (removes/re-adds its display entity for the model's viewers). */
    default void setVisible(boolean visible) {}

    default boolean isVisible() {
        return true;
    }

    default @NotNull Collection<ModelBone> getChildren() {
        return List.of();
    }
}
