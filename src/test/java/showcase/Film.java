package showcase;

import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.metadata.display.AbstractDisplayMeta;
import net.minestom.server.instance.Instance;
import ca.atlasengine.multipart.ModelEngine;

/**
 * One anecdote as a film for one player in the city, from its first moment to its last: a camera of their own, and bars at the
 * top and the bottom. They stay where they are, and go on from there. It begins and ends in the dark.
 */
final class Film {
    /** Ticks the client takes to glide the camera to each new position. */
    private static final int GLIDE = 3;

    final Life.Scene scene;
    private final Visitor player;
    private final Pos at;
    private final Entity camera = new Entity(EntityType.ITEM_DISPLAY);

    /** Their screen is black already. {@code at}: where they are when it is over. */
    Film(Visitor player, Instance world, Life.Scene scene, Pos at) {
        this.player = player; this.scene = scene; this.at = at;
        scene.begin();
        camera.setNoGravity(true);
        camera.setAutoViewable(false);
        ((AbstractDisplayMeta) camera.getEntityMeta()).setPosRotInterpolationDuration(GLIDE);
        camera.setInstance(world, view()).join();
        player.sit(at);
        camera.addViewer(player);
        ModelEngine.spectate(player, camera);
        Sounds.through(player, camera);
        player.showBossBar(Panel.BARS);
    }

    /** One tick of it. */
    void step() { camera.teleport(view()); }
    /** How many ticks are left. */
    int left() { return scene.end() - scene.now(); }

    private Pos view() {
        Takes.View view = scene.take.view(scene.now());
        Vec look = view.target().sub(view.eye());
        return view.eye().asPos().withView((float) Math.toDegrees(Math.atan2(-look.x(), look.z())), (float) -Math.toDegrees(Math.atan2(look.y(), Math.hypot(look.x(), look.z()))));
    }

    /** It is black again: they are on foot where they were. */
    void close() {
        gone();
        player.walk(at);
    }
    /** They have left the city in the middle of it. */
    void gone() {
        player.hideBossBar(Panel.BARS);
        Sounds.through(player, null);
        ModelEngine.stopSpectating(player);
        camera.remove();
    }
}
