package ca.atlasengine.resourcepack.multipart.generator;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnimationRendererParityTest {
    @Test
    void detectsTheSameLegacyVersionsAsTheRustRenderer() {
        assertTrue(ModelGenerator.usesLegacyAnimationCoordinates("4.10"));
        assertFalse(ModelGenerator.usesLegacyAnimationCoordinates("5.0"));
        assertFalse(ModelGenerator.usesLegacyAnimationCoordinates(""));
    }

    @Test
    void modernCoordinatesCancelTheRuntimeLegacyMirror() {
        JsonObject rot = new JsonObject();
        rot.addProperty("x", 10); rot.addProperty("y", 20); rot.addProperty("z", 30);
        JsonObject pos = new JsonObject();
        pos.addProperty("x", "query.anim_time * 2"); pos.addProperty("y", 2); pos.addProperty("z", 3);
        JsonArray anims = new JsonArray();
        anims.add(animationWithPoints(rot, pos));

        JsonObject generated = AnimationGenerator.generate(anims, false);
        JsonObject rotation = point(generated, "rotation");
        JsonObject position = point(generated, "position");

        assertEquals(-10, rotation.get("x").getAsInt());
        assertEquals(-20, rotation.get("y").getAsInt());
        assertEquals(30, rotation.get("z").getAsInt());
        assertEquals("-(query.anim_time * 2)", position.get("x").getAsString());
        assertEquals(2, position.get("y").getAsInt());
        assertEquals(3, position.get("z").getAsInt());
    }

    @Test
    void legacyCoordinatesPassThroughForTheRuntimeMirror() {
        JsonObject rot = new JsonObject();
        rot.addProperty("x", 10); rot.addProperty("y", 20); rot.addProperty("z", 30);
        JsonObject pos = new JsonObject();
        pos.addProperty("x", 1); pos.addProperty("y", 2); pos.addProperty("z", 3);
        JsonArray anims = new JsonArray();
        anims.add(animationWithPoints(rot, pos));

        JsonObject generated = AnimationGenerator.generate(anims, true);

        assertEquals(10, point(generated, "rotation").get("x").getAsInt());
        assertEquals(1, point(generated, "position").get("x").getAsInt());
    }

    private static JsonObject animationWithPoints(JsonObject rotation, JsonObject position) {
        JsonArray keyframes = new JsonArray();
        keyframes.add(keyframe("rotation", rotation));
        keyframes.add(keyframe("position", position));
        JsonObject animator = new JsonObject();
        animator.addProperty("name", "arm");
        animator.addProperty("type", "bone");
        animator.add("keyframes", keyframes);
        JsonObject animators = new JsonObject();
        animators.add("uuid", animator);
        JsonObject anim = new JsonObject();
        anim.addProperty("name", "wave");
        anim.addProperty("length", 1);
        anim.add("animators", animators);
        return anim;
    }

    private static JsonObject keyframe(String channel, JsonObject point) {
        JsonArray points = new JsonArray();
        points.add(point);
        JsonObject kf = new JsonObject();
        kf.addProperty("channel", channel);
        kf.addProperty("time", 0);
        kf.addProperty("interpolation", "linear");
        kf.add("data_points", points);
        return kf;
    }

    private static JsonObject point(JsonObject generated, String channel) {
        return generated.getAsJsonObject("wave")
                .getAsJsonObject("bones")
                .getAsJsonObject("arm")
                .getAsJsonObject(channel)
                .getAsJsonObject("0.0")
                .getAsJsonArray("post")
                .get(0).getAsJsonObject();
    }
}
