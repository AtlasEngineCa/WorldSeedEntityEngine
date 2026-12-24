package showcase;

import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Metadata;
import net.minestom.server.entity.MetadataDef;
import net.minestom.server.entity.Player;
import net.minestom.server.network.packet.server.play.CameraPacket;
import net.minestom.server.network.packet.server.play.DestroyEntitiesPacket;
import net.minestom.server.network.packet.server.play.EntityMetaDataPacket;
import net.minestom.server.network.packet.server.play.EntityPositionSyncPacket;
import net.minestom.server.network.packet.server.play.SetPassengersPacket;
import net.minestom.server.network.packet.server.play.SpawnEntityPacket;
import net.minestom.server.network.packet.server.play.data.PositionPath;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Turns the film's camera into a player's eyes, unseen. The client looks from the eyes of the entity it follows, and when
 * that entity changes, the height of the eyes goes half of the way to the new one every tick. The camera is a display,
 * whose eyes are at its feet: from it straight to the player, the picture would drop to the ground and come up again.
 * So while the camera is at rest the client gets something to look from that rides on it, whose eyes are as high as we
 * like (an interaction entity's are at 0.85 of its height). They rise to a player's, and the camera sinks by as much.
 */
final class Eyes {
    /** How long it takes. */
    static final int TICKS = 26;
    private static final float PART = 0.85f;

    private final Stage stage;
    private final Player player;
    private final int id = Entity.generateId();
    private int tick;
    /** How high they are for the client now. */
    private double high;

    Eyes(Stage stage, Player player) {
        this.stage = stage; this.player = player;
        Pos here = stage.camera().getPosition();
        player.sendPackets(new SpawnEntityPacket(id, UUID.randomUUID(), EntityType.INTERACTION, here, here.yaw(), 0, Vec.ZERO), height(0),
                new EntityPositionSyncPacket(id, new PositionPath.Linear(here), here.yaw(), here.pitch(), here.yaw(), false),   // the spawn packet turns it only to the nearest degree or so
                new SetPassengersPacket(stage.camera().getEntityId(), List.of(id)), new CameraPacket(id));
    }

    /** One tick of it, before the camera's; true when a player can take over. */
    boolean step() {
        double t = Math.min(1, ++tick / (double) (TICKS - 6)), want = Stage.EYES * t * t * (3 - 2 * t);
        player.sendPacket(height(high + 2 * (want - high)));   // the client goes half of the way there
        high = want;
        stage.sink(want);
        return tick >= TICKS;
    }

    /** The player looks through their own eyes by now, or has gone. */
    void close() {
        stage.sink(0);
        player.sendPacket(new DestroyEntitiesPacket(id));
    }

    private EntityMetaDataPacket height(double eyes) {
        return new EntityMetaDataPacket(id, Map.of(MetadataDef.Interaction.HEIGHT.index(), Metadata.Float((float) (eyes / PART))));
    }
}
