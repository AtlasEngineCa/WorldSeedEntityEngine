package showcase;

import net.minestom.server.Auth;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Vec;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The camera of every anecdote: from its first tick to its last, slow, and never inside a wall. */
class FilmTest {
    private static final double BLOCKS = 3.0, DEGREES = 9;

    @Test
    void everyFilmIsCalmAndWhole() throws Exception {
        MinecraftServer.init(new Auth.Offline());
        GpuPack.load();
        var world = MinecraftServer.getInstanceManager().createInstanceContainer(Stage.dimension());
        world.setGenerator(Stage.terrain());
        for (int x = -14; x <= 14; x++) for (int z = -14; z <= 14; z++) world.loadChunk(x, z).join();
        Stage stage = new Stage(world);
        stage.startCity();
        Life life = new Life(stage, world);
        for (var tale : Anecdotes.Tale.values()) {
            var scene = life.scene(tale);
            assertTrue(scene.take.from() <= -Life.LEAD && scene.take.to() >= scene.end(), tale + " runs from " + scene.take.from() + " to " + scene.take.to() + ", not to " + scene.end());
            for (int t = -Life.LEAD; t + 20 <= scene.end(); t++) {
                var now = scene.take.view(t);
                var next = scene.take.view(t + 20);
                assertFalse(Anecdotes.wall(now.eye().x(), now.eye().y(), now.eye().z()), tale + " is in a wall at " + t);
                double blocks = now.eye().distance(next.eye()), degrees = Math.toDegrees(aim(now).angle(aim(next)));
                assertTrue(blocks <= BLOCKS, tale + " moves " + blocks + " blocks in the second from " + t);
                assertTrue(degrees <= DEGREES, tale + " turns " + degrees + " degrees in the second from " + t);
            }
        }
    }

    private static Vec aim(Takes.View view) { return view.target().sub(view.eye()); }
}
