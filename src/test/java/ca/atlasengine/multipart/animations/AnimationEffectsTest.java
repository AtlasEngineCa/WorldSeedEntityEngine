package ca.atlasengine.multipart.animations;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import ca.atlasengine.resourcepack.multipart.generator.AnimationGenerator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Blockbench "effects" animator (sound/particle/timeline) must survive AnimationGenerator into the
 *  generated animation JSON so the runtime can fire it. (Bone animators used to be the only ones kept.) */
class AnimationEffectsTest {

    private static JsonObject dataPoint(String key, String value) {
        JsonObject obj = new JsonObject();
        obj.addProperty(key, value);
        return obj;
    }

    private JsonObject generateFrom(JsonArray animators) {
        JsonObject animatorMap = new JsonObject();
        if (!animators.isEmpty()) animatorMap.add("fx", animators.get(0).getAsJsonObject());
        JsonObject anim = new JsonObject();
        anim.addProperty("name", "test");
        anim.addProperty("length", 2.0);
        anim.addProperty("loop", "loop");
        anim.add("animators", animatorMap);
        JsonArray animations = new JsonArray();
        animations.add(anim);
        return AnimationGenerator.generate(animations);
    }

    @Test
    void soundAndParticleEffectsSurviveGeneration() {
        JsonArray soundPoints = new JsonArray();
        soundPoints.add(dataPoint("effect", "minecraft:block.anvil.land"));
        JsonObject soundKf = new JsonObject();
        soundKf.addProperty("channel", "sound");
        soundKf.addProperty("time", 0.5);
        soundKf.add("data_points", soundPoints);

        JsonObject particlePoint = new JsonObject();
        particlePoint.addProperty("effect", "minecraft:flame");
        particlePoint.addProperty("locator", "muzzle");
        JsonArray particlePoints = new JsonArray();
        particlePoints.add(particlePoint);
        JsonObject particleKf = new JsonObject();
        particleKf.addProperty("channel", "particle");
        particleKf.addProperty("time", 1.0);
        particleKf.add("data_points", particlePoints);

        JsonArray keyframes = new JsonArray();
        keyframes.add(soundKf);
        keyframes.add(particleKf);

        JsonObject effectAnimator = new JsonObject();
        effectAnimator.addProperty("name", "effects");
        effectAnimator.addProperty("type", "effect");
        effectAnimator.add("keyframes", keyframes);

        JsonArray animators = new JsonArray();
        animators.add(effectAnimator);
        JsonObject out = generateFrom(animators);
        JsonArray effects = out.getAsJsonObject("test").getAsJsonArray("effects");

        assertEquals(2, effects.size(), "both effect keyframes should be emitted");
        assertEquals("sound", effects.get(0).getAsJsonObject().get("channel").getAsString());
        assertEquals("minecraft:block.anvil.land", effects.get(0).getAsJsonObject().get("effect").getAsString());
        assertEquals(0.5, effects.get(0).getAsJsonObject().get("time").getAsDouble());
        assertEquals("particle", effects.get(1).getAsJsonObject().get("channel").getAsString());
        assertEquals("muzzle", effects.get(1).getAsJsonObject().get("locator").getAsString());
    }

    @Test
    void modelWithNoEffectsGetsEmptyEffectsArray() {
        JsonObject out = generateFrom(new JsonArray());
        assertTrue(out.getAsJsonObject("test").getAsJsonArray("effects").isEmpty());
    }
}
