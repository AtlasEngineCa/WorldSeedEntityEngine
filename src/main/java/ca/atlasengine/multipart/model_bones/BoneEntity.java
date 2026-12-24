package ca.atlasengine.multipart.model_bones;

import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.LivingEntity;
import net.minestom.server.entity.Player;
import net.minestom.server.network.packet.server.play.SpawnEntityPacket;
import net.minestom.server.network.packet.server.play.EntityRotationPacket;
import net.minestom.server.tag.Tag;
import ca.atlasengine.multipart.GenericModel;
import org.jetbrains.annotations.NotNull;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@org.jetbrains.annotations.ApiStatus.Internal
public class BoneEntity extends LivingEntity {
    private final GenericModel model;
    private final String name;
    private volatile boolean visualPacketsSuppressed;
    private final Set<Player> excludedVisualViewers = ConcurrentHashMap.newKeySet();
    private boolean spawnAtOwnPosition;

    public void includeVisualViewer(Player player) { excludedVisualViewers.remove(player); }
    public void excludeVisualViewer(Player player) { excludedVisualViewers.add(player); }

    public void setVisualPacketsSuppressed(boolean suppressed) { visualPacketsSuppressed = suppressed; }

    public BoneEntity(@NotNull EntityType entityType, GenericModel model, String name) {
        super(entityType);
        this.setAutoViewable(false);
        setTag(Tag.String("WSEE"), "part");
        this.model = model;
        this.name = name;

        this.setNoGravity(true);
        this.setSynchronizationTicks(Integer.MAX_VALUE);
    }

    @Override
    public @NotNull Set<? extends Player> getViewers() {
        if (visualPacketsSuppressed) return Set.of();
        if (excludedVisualViewers.isEmpty()) return model.getViewers();
        Set<? extends Player> modelViewers = model.getViewers();
        Set<Player> filtered = new HashSet<>(modelViewers.size());
        for (Player p : modelViewers) {
            if (!excludedVisualViewers.contains(p)) filtered.add(p);
        }
        return filtered;
    }

    @Override
    public void remove() {
        excludedVisualViewers.clear();
        super.remove();
    }

    public GenericModel getModel() {
        return model;
    }

    public String getName() {
        return name;
    }

    @Override
    public void setView(float yaw, float pitch, float headRotation) {
        if (getEntityType() != EntityType.ITEM_DISPLAY) {
            super.setView(yaw, pitch, headRotation);
            return;
        }
        Pos previous = getPosition();
        Pos next = previous.withView(yaw, pitch);
        // Retain full server precision, but compare the bytes that the client receives.
        // Compare against current position so teleports cannot leave a stale view cache.
        boolean changed = angleByte(previous.yaw()) != angleByte(next.yaw())
                || angleByte(previous.pitch()) != angleByte(next.pitch());
        setPositionInternal(next, Pos.fixYaw(headRotation));
        if (changed) synchronizeView();
    }

    private static byte angleByte(float angle) { return (byte) (angle * 256f / 360f); }

    @Override
    protected void synchronizeView() {
        if (getEntityType() != EntityType.ITEM_DISPLAY) {
            super.synchronizeView();
            return;
        }
        Pos position = getPosition();
        // DisplayRenderer uses entity yaw/pitch; it has no independently rotating head.
        sendPacketToViewers(new EntityRotationPacket(getEntityId(), position.yaw(), position.pitch(), isOnGround()));
    }

    @Override
    public void tick(long time) {
    }

    /**
     * Makes new viewers spawn this display at its own position instead of the model origin.
     * Needed by bones that are placed by teleporting rather than by a display translation:
     * unchanged positions are not resent, so the spawn packet has to carry the right one.
     */
    public void spawnAtOwnPosition() {
        this.spawnAtOwnPosition = true;
    }

    @Override
    public void updateNewViewer(@NotNull Player player) {
        Pos position = this.getPosition();
        Pos spawnPos = this.getEntityType() == EntityType.ITEM_DISPLAY && !spawnAtOwnPosition
                ? model.getPosition().withView(position.yaw(), position.pitch())
                : position;
        var spawnPacket = new SpawnEntityPacket(this.getEntityId(), this.getUuid(), this.getEntityType(), spawnPos, spawnPos.yaw(), 0, Vec.ZERO);

        player.sendPacket(spawnPacket);
        player.sendPacket(getMetadataPacket());

        if (this.getEntityType() == EntityType.ZOMBIE || this.getEntityType() == EntityType.ARMOR_STAND) {
            // Minestom 26.4+ returns null when no slot holds an item.
            var equipment = getEquipmentsPacket();
            if (equipment != null) player.sendPacket(equipment);
        }
    }
}
