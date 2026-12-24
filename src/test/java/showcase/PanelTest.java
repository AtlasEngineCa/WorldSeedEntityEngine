package showcase;

import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import showcase.Panel.Gear;
import showcase.Panel.State;

import javax.imageio.ImageIO;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PanelTest {
    private static String gears(State state) {
        return IntStream.range(0, state.all()).mapToObj(state::gear).map(gear -> gear.name().substring(0, 2)).collect(Collectors.joining(" "));
    }

    @Test
    void gearsFillInOrder() {
        assertEquals("BR BR DA DA DA", gears(new State(5, 2, 0)));
        assertEquals("BR BR CR DA DA", gears(new State(5, 3, 1)));
        assertEquals("BR BR BR BR CR", gears(new State(5, 5, 1)));
        assertEquals("BR BR BR BR BR", gears(new State(5, 5, 0)));
    }

    @Test
    void everyAnecdoteHasAGear() {
        int all = Anecdotes.Tale.values().length;
        long gears = Panel.text(new State(all, 0, 0), true).children().stream().flatMapToInt(part -> ((TextComponent) part).content().chars()).filter(c -> c >= '\ue140' && c < '\ue143').count();
        assertEquals(all, gears);
    }

    /** What the client adds up with the fonts in the pack: 0 in all, and every row begins where it should. */
    @Test
    void theClientBeginsItInTheCenter(@TempDir Path pack) throws IOException {
        Panel.font(pack);
        for (State state : new State[]{new State(16, 0, 0), new State(16, 9, 1), new State(16, 16, 0)}) for (boolean moved : new boolean[]{true, false}) {
            double at = 0, first = moved ? (1 << 14) + 6 : -51;
            String font = "";
            for (Component part : Panel.text(state, moved).children()) {
                String name = part.style().font().value();
                Map<Character, Double> advances = advances(pack, name);
                for (char c : ((TextComponent) part).content().toCharArray()) {
                    boolean picture = c < '\ue100' || c >= '\ue140';
                    if (picture && !name.equals(font)) { assertEquals(first, at, name); font = name; }
                    assertTrue(advances.containsKey(c), name + " has no " + Integer.toHexString(c));
                    at += advances.get(c);
                }
            }
            assertEquals("panel3", font);
            assertEquals(0, at);
        }
        assertEquals(3, Gear.values().length);
    }

    private static Map<Character, Double> advances(Path pack, String font) throws IOException {
        var all = new HashMap<Character, Double>();
        for (var each : JsonParser.parseString(Files.readString(pack.resolve("assets/wsee/font/" + font + ".json"))).getAsJsonObject().getAsJsonArray("providers")) {
            var provider = each.getAsJsonObject();
            if (provider.has("advances")) { provider.getAsJsonObject("advances").entrySet().forEach(one -> all.put(one.getKey().charAt(0), one.getValue().getAsDouble())); continue; }
            var image = ImageIO.read(pack.resolve("assets/wsee/textures/font").resolve(provider.get("file").getAsString().substring("wsee:font/".length())).toFile());
            String chars = provider.getAsJsonArray("chars").get(0).getAsString();
            int cell = image.getWidth() / chars.length();
            for (int i = 0; i < chars.length(); i++) {
                int wide = 0;
                for (int x = 0; x < cell; x++) for (int y = 0; y < image.getHeight(); y++) if (image.getRGB(i * cell + x, y) >>> 24 != 0) wide = x + 1;
                all.put(chars.charAt(i), wide + 1.0);
            }
        }
        return all;
    }
}
