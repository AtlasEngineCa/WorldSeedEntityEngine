package showcase;

import net.minestom.server.coordinate.Pos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import showcase.Anecdotes.Tale;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One player and two stories. */
class AnecdotesTest {
    private final UUID who = UUID.randomUUID();
    private Pos smith = Pos.ZERO, fetch = new Pos(500, 0, 0);
    private boolean wall;
    private final List<Anecdotes.Scene> scenes = List.of(new Anecdotes.Scene(Tale.SMITH, () -> List.of(smith)), new Anecdotes.Scene(Tale.FETCH, () -> List.of(fetch)));
    private final Anecdotes anecdotes = new Anecdotes(scenes, (x, _, _) -> wall && Math.floor(x) == 1);

    @Test
    void theNearestThatIsNotTheirsYet() {
        Pos at = new Pos(3, 0, 4);
        assertNull(anecdotes.find(who, new Pos(Anecdotes.RADIUS + 1, 0, 0)), "too far away");
        assertEquals(Tale.SMITH, anecdotes.find(who, at));
        fetch = new Pos(3, 0, 6);
        assertEquals(Tale.FETCH, anecdotes.find(who, at));
        anecdotes.collect(who, Tale.FETCH);
        assertEquals(Tale.SMITH, anecdotes.find(who, at));
        anecdotes.collect(who, Tale.SMITH);
        anecdotes.collect(who, Tale.SMITH);
        assertNull(anecdotes.find(who, at));
        assertEquals(2, anecdotes.collected(who));
        assertEquals(Tale.FETCH, anecdotes.find(UUID.randomUUID(), at));
    }

    @Test
    void notThroughAWall() {
        wall = true;
        assertNull(anecdotes.find(who, new Pos(4, 0, 0)));
        wall = false;
        assertEquals(Tale.SMITH, anecdotes.find(who, new Pos(4, 0, 0)));
    }

    /** A post in front of one side of it is no reason not to see it, a wall in front of half of it is. */
    @Test
    void mostOfItHasToBeInSight() {
        double[] post = {0.25, 0.5};
        var behind = new Anecdotes(scenes, (x, _, z) -> x >= 1 && x < 1.3 && z >= post[0] && z < post[1]);
        assertEquals(Tale.SMITH, behind.find(who, new Pos(10, 0, 0)), "a post");
        post[0] = -0.05;
        assertNull(behind.find(who, new Pos(10, 0, 0)), "half a wall");
    }

    @Test
    void itSoundsFromWhereTheStoryIs() {
        assertEquals(new Pos(8, 5 + Stage.EYES, -3), Anecdotes.source(new Pos(0, 5, 0), new Pos(8, 5, -3)));
        Pos close = Anecdotes.source(new Pos(10, 5, 10), new Pos(10, 5, 10.5));
        assertEquals(0, close.distance(new Pos(10, 5 + Stage.EYES, 12)), 1e-9, "no closer than two blocks");
        Pos same = Anecdotes.source(new Pos(10, 5, 10, 90, 0), new Pos(10, 5, 10));
        assertEquals(0, same.distance(new Pos(8, 5 + Stage.EYES, 10)), 1e-9, "straight ahead");
        smith = new Pos(-6, 0, 0);
        assertEquals(new Pos(-6, Stage.EYES, 0), anecdotes.from(Tale.SMITH, Pos.ZERO));
    }

    @Test
    void keptInAFile(@TempDir Path folder) throws IOException {
        Path file = folder.resolve("new/anecdotes.txt");
        Anecdotes first = new Anecdotes(scenes, (_, _, _) -> false, file);
        first.defended(who);
        first.defended(who);
        first.collect(who, Tale.SMITH);
        first.collect(who, Tale.SMITH);
        assertEquals(List.of(who + " DEFENDED", who + " SMITH"), Files.readAllLines(file));

        Files.writeString(file, "nobody SMITH\n" + who + " NO_SUCH_STORY\n" + who + " FET", StandardOpenOption.APPEND);
        Anecdotes again = new Anecdotes(scenes, (_, _, _) -> false, file);
        assertTrue(again.hero(who));
        assertTrue(again.has(who, Tale.SMITH));
        assertFalse(again.has(who, Tale.FETCH));
        assertEquals(1, again.collected(who));
        assertEquals(0, again.collected(UUID.randomUUID()));
    }
}
