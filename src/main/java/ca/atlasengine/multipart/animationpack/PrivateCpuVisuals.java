package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.metadata.display.ItemDisplayMeta;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.model_bones.display_entity.ModelBonePartDisplay;

import java.util.*;

/**
 * Ordinary item displays of a GPU model for one viewer who chose the legacy pack, which has no
 * shaders. No model, animation handler, helper or hitbox is cloned.
 */
final class PrivateCpuVisuals implements AutoCloseable {
    private final GenericModelImpl model;
    private final Player viewer;
    private final Point anchor;
    private final Map<ModelBonePartDisplay,Entity> entities=new LinkedHashMap<>();
    private final DisplayInterpolationBudget.Cursor interpolation;
    private ClientDisplayBarrier poseReset;

    PrivateCpuVisuals(GenericModelImpl model,Player viewer,Map<String,DisplayPose> poses,DisplayInterpolationBudget budget) {
        this.model=model;this.viewer=viewer;anchor=model.getPosition();interpolation=budget.cursor();
        Pos spawn=new Pos(anchor.x(),anchor.y(),anchor.z());
        try {
            for(var part:model.getParts())if(part instanceof ModelBonePartDisplay bone && bone.getEntity()!=null) {
                bone.excludeVisualViewer(viewer);
                Entity entity=new Entity(EntityType.ITEM_DISPLAY);
                entities.put(bone,entity);
                entity.setAutoViewable(false);entity.setNoGravity(true);
                var meta=(ItemDisplayMeta)entity.getEntityMeta();
                meta.setDisplayContext(ItemDisplayMeta.DisplayContext.FIXED);meta.setBrightnessOverride(model.displayBrightness());
                meta.setViewRange(1000);meta.setPosRotInterpolationDuration(0);meta.setTransformationInterpolationDuration(0);
                var pose=poses.get(bone.getName());if(pose!=null)pose.apply(meta);
                meta.setItemStack(bone.privateVisualItem());
                entity.setInstance(model.getInstance(),spawn).join();
                entity.addViewer(viewer);
            }
        } catch(RuntimeException failure){close();throw failure;}
    }

    void update(Map<String,DisplayPose> live) {
        boolean resetConsumed=poseReset!=null && poseReset.ready(List.of(viewer));
        if(resetConsumed){poseReset.close();poseReset=null;}
        int duration=interpolation.advance(live,resetConsumed);
        Point travel=model.getPosition().sub(anchor);int brightness=model.displayBrightness();
        // One bundle for the rig, so packet delivery cannot split bone updates.
        GpuPoseStreamer.bundle(List.of(viewer),()->entities.forEach((bone,entity)->{
            var meta=(ItemDisplayMeta)entity.getEntityMeta();meta.setNotifyAboutChanges(false);
            var pose=live.get(bone.getName());if(pose!=null)pose.translated(travel).apply(meta);
            meta.setTransformationInterpolationStartDelta(0);meta.setTransformationInterpolationDuration(duration);
            meta.setItemStack(bone.privateVisualItem());meta.setBrightnessOverride(brightness);
            var source=(ItemDisplayMeta)bone.getEntity().getEntityMeta();
            var overrides=bone.getViewerGlowOverrides();var color=overrides.get(viewer.getUuid());
            meta.setHasGlowingEffect(overrides.containsKey(viewer.getUuid())?color!=null:source.isHasGlowingEffect());
            meta.setGlowColorOverride(color==null?source.getGlowColorOverride():color.red()<<16|color.green()<<8|color.blue());
            meta.setNotifyAboutChanges(true);
        }));
        if(interpolation.resetting() && poseReset==null)poseReset=ClientDisplayBarrier.poseReset(List.of(viewer));
    }

    @Override public void close() {
        if(poseReset!=null){poseReset.close();poseReset=null;}
        entities.forEach((bone,entity)->{bone.includeVisualViewer(viewer);entity.remove();});
        entities.clear();
    }
}
