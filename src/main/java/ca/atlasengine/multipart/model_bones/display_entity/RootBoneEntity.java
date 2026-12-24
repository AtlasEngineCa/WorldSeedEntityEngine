package ca.atlasengine.multipart.model_bones.display_entity;

import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.metadata.other.ArmorStandMeta;
import net.minestom.server.network.packet.server.play.SetPassengersPacket;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.model_bones.BoneEntity;
import ca.atlasengine.multipart.model_bones.ModelBone;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.HashSet;

@org.jetbrains.annotations.ApiStatus.Internal
public class RootBoneEntity extends BoneEntity {
    /** Send after a group of display spawns; absent passenger IDs are ignored by vanilla. */
    public static void refreshModelPassengers(GenericModel model,Player player) {
        var roots=new HashSet<RootBoneEntity>();
        // While the GPU draws the bones, neither they nor their roots exist on the client.
        for(var part:model.getParts())if(part instanceof ModelBonePartDisplay display && !display.isRenderSuppressed()
                && display.getRootCarrier() instanceof RootBoneEntity root)roots.add(root);
        roots.forEach(root->root.refreshVisualPassengers(player));
    }
    /** Send after all display spawns; the vanilla client ignores not-yet-existing passenger IDs. */
    public void refreshVisualPassengers(Player player) {
        var parts = new ArrayList<Integer>();
        for (ModelBone part : this.getModel().getParts()) {
            Entity entity = part.getEntity();
            if (entity == null || entity.getEntityType() != EntityType.ITEM_DISPLAY) continue;
            if (part instanceof ModelBonePartDisplay display) {
                Entity ownerRoot = ownerRootOf(display);
                if (ownerRoot != null && ownerRoot != this) continue;
            }
            parts.add(entity.getEntityId());
        }
        player.sendPacket(new SetPassengersPacket(getEntityId(), parts));
    }

    private static Entity ownerRootOf(ModelBonePartDisplay display) {
        ModelBonePartDisplay cur = display;
        while (cur.getParent() instanceof ModelBonePartDisplay parent) cur = parent;
        return cur.getRootCarrier();
    }
    public RootBoneEntity(GenericModel model) {
        super(EntityType.ARMOR_STAND, model, "root");

        ArmorStandMeta meta = (ArmorStandMeta) this.getEntityMeta();
        meta.setMarker(true);

        this.setInvisible(true);
        this.setNoGravity(true);
    }

    @Override
    public void updateNewViewer(@NotNull Player player) {
        super.updateNewViewer(player);
        refreshVisualPassengers(player);
    }
}
