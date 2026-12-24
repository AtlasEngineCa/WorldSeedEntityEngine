package ca.atlasengine.multipart.animationpack;

import net.minestom.server.component.DataComponents;
import net.minestom.server.coordinate.Point;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.metadata.other.ItemFrameMeta;
import net.minestom.server.instance.Instance;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.network.packet.server.play.EntityPositionSyncPacket;
import net.minestom.server.network.packet.server.play.data.PositionPath;
import net.minestom.server.utils.Direction;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import org.jetbrains.annotations.Nullable;

/**
 * Owns one viewer's map-upload passengers for the lifetime of a map binding.
 * <p>
 * The client only refreshes a map's texture while an item frame showing that map is drawn, so
 * every GPU model keeps two invisible frames riding each of its viewers. They do not ride the
 * player directly: the client copies a vehicle's whole passenger list on every change, and with
 * a thousand models in view one more frame would rewrite a list of thousands, once per frame
 * attached. The frames ride small anchors instead, {@value #PER_ANCHOR} to an anchor, and only
 * the anchors ride the player.
 */
final class MapUploadViewer implements AutoCloseable {
    static final int PER_ANCHOR = 32;
    /** Riders take their position from their vehicle; the periodic resync would only cost packets. */
    private static final long NO_PERIODIC_SYNC = Integer.MAX_VALUE;
    private static final Map<Player, List<Entity>> ANCHORS = new WeakHashMap<>();
    /** The entity a player watches through, when it is not the player itself. */
    private static final Map<Player, Entity> CAMERAS = new WeakHashMap<>();

    /** Never ticks: it only carries a map to one client, and takes its position from its vehicle. */
    private static final class Rider extends Entity {
        Rider(EntityType type) { super(type); }
        @Override public void tick(long time) { }
    }

    private final Player player;
    private final List<Entity> helpers = new ArrayList<>(2);
    private Point lastSync;


    private MapUploadViewer(Player player) {
        this.player = player;
        lastSync = carrier(player).getPosition();
    }

    static MapUploadViewer attach(Player player, Instance instance, int mapId) {
        var viewer = new MapUploadViewer(player);
        try {
            Entity currentCarrier = carrier(player);
            for (Direction direction : new Direction[] {Direction.NORTH, Direction.SOUTH}) {
                Entity helper = new Rider(EntityType.ITEM_FRAME);
                viewer.helpers.add(helper);
                helper.setAutoViewable(false);
                helper.setNoGravity(true);
                helper.setInvisible(true);
                helper.setSynchronizationTicks(NO_PERIODIC_SYNC);
                ItemFrameMeta meta = (ItemFrameMeta) helper.getEntityMeta();
                meta.setDirection(direction);
                meta.setItem(ItemStack.of(Material.FILLED_MAP).with(DataComponents.MAP_ID, mapId));
                helper.setInstance(instance, currentCarrier.getPosition()).join();
                helper.addViewer(player);
                anchor(player, instance).addPassenger(helper);
            }
            return viewer;
        } catch (RuntimeException failure) {
            viewer.close();
            throw failure;
        }
    }

    /**
     * Where a player looks from, and what the frames ride: the player, or the entity it watches through. A frame the
     * camera cannot see is not drawn, and then its map stops refreshing and every model using it
     * freezes on screen.
     */
    static Entity carrier(Player player) {
        synchronized (ANCHORS) {
            Entity camera = CAMERAS.get(player);
            return camera != null && !camera.isRemoved() && camera.getInstance() == player.getInstance() ? camera : player;
        }
    }

    /** Puts every anchor on the player's carrier, for instance back on the player when the camera was removed. */
    private static void remount(Player player) {
        synchronized (ANCHORS) {
            Entity carrier = carrier(player);
            for (Entity anchor : ANCHORS.getOrDefault(player, List.of())) {
                Entity vehicle = anchor.getVehicle();
                if (vehicle == carrier || anchor.isRemoved() || anchor.getInstance() != carrier.getInstance()) continue;
                if (vehicle != null) vehicle.removePassenger(anchor);
                carrier.addPassenger(anchor);
            }
        }
    }

    /** Moves {@code player}'s frames onto {@code camera}, or back onto the player when it is null. */
    static void watchThrough(Player player, @Nullable Entity camera) {
        synchronized (ANCHORS) {
            if (camera == null) CAMERAS.remove(player);
            else CAMERAS.put(player, camera);
            remount(player);
        }
    }

    /** An anchor riding the player's carrier with room for one more frame, created if none has room. */
    private static Entity anchor(Player player, Instance instance) {
        synchronized (ANCHORS) {
            List<Entity> anchors = ANCHORS.computeIfAbsent(player, _ -> new ArrayList<>());
            remount(player);
            anchors.removeIf(anchor -> {
                boolean stale = anchor.isRemoved() || anchor.getInstance() != instance;
                if (stale) discard(player, anchor);
                return stale;
            });
            for (Entity anchor : anchors) if (anchor.getPassengers().size() < PER_ANCHOR) return anchor;
            // An item display without an item draws nothing.
            Entity anchor = new Rider(EntityType.ITEM_DISPLAY);
            anchor.setAutoViewable(false);
            anchor.setNoGravity(true);
            anchor.setSynchronizationTicks(NO_PERIODIC_SYNC);
            Entity carrier = carrier(player);
            anchor.setInstance(instance, carrier.getPosition()).join();
            anchor.addViewer(player);
            carrier.addPassenger(anchor);
            anchors.add(anchor);
            return anchor;
        }
    }

    /** Removes an anchor that carries no frames any more. */
    private static void release(Player player, Entity anchor) {
        synchronized (ANCHORS) {
            if (!anchor.getPassengers().isEmpty()) return;
            List<Entity> anchors = ANCHORS.get(player);
            if (anchors != null) anchors.remove(anchor);
            discard(player, anchor);
        }
    }

    private static void discard(Player player, Entity anchor) {
        Entity vehicle = anchor.getVehicle();
        if (vehicle != null) vehicle.removePassenger(anchor);
        if (!anchor.isRemoved()) anchor.remove();
    }

    void syncPosition() {
        if (!helpers.isEmpty() && helpers.getFirst().getVehicle() instanceof Entity anchor && anchor.getVehicle() != carrier(player))
            remount(player);
        Point current = carrier(player).getPosition();
        if (lastSync.distanceSquared(current) < 16 * 16) return;
        // A player or camera teleport can leave passengers in an unloaded chunk on the client.
        var synced = new LinkedHashSet<Entity>();
        for (var helper : helpers) {
            if (helper.getVehicle() != null) synced.add(helper.getVehicle());
            synced.add(helper);
        }
        for (var entity : synced) {
            var position = entity.getPosition();
            player.sendPacket(
                    new EntityPositionSyncPacket(
                            entity.getEntityId(),
                            new PositionPath.Linear(position),
                            position.yaw(),
                            position.pitch(),
                            entity.getHeadRotation(),
                            false));
        }
        lastSync = current;
    }

    @Override
    public void close() {
        for (var helper : helpers) {
            Entity anchor = helper.getVehicle();
            if (anchor != null) anchor.removePassenger(helper);
            helper.remove();
            if (anchor != null && anchor != player) release(player, anchor);
        }
        helpers.clear();
    }
}
