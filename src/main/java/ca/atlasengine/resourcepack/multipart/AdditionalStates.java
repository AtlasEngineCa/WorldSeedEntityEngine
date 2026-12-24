package ca.atlasengine.resourcepack.multipart;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import ca.atlasengine.resourcepack.multipart.generator.TextureGenerator;
import ca.atlasengine.resourcepack.multipart.parser.ModelParser;

import java.util.HashMap;
import java.util.Map;

@org.jetbrains.annotations.ApiStatus.Internal
public class AdditionalStates {
    public final Map<String, StateDescription> states = new HashMap<>();

    private AdditionalStates() {
    }

    public AdditionalStates(JsonObject obj, Map<String, TextureGenerator.TextureData> data) {
        Map<String, String> nameMapping = new HashMap<>();

        for (var entry : data.entrySet()) {
            nameMapping.put(entry.getValue().name(), entry.getValue().id());
        }

        for (var entry : obj.entrySet()) {
            String k = entry.getKey();
            JsonElement v = entry.getValue();
            if (!v.isJsonObject()) continue;
            Map<String, String> mappings = new HashMap<>();

            for (var sub : v.getAsJsonObject().entrySet()) {
                JsonElement y = sub.getValue();
                if (y.isJsonPrimitive() && y.getAsJsonPrimitive().isString()) {
                    String mapped = nameMapping.get(y.getAsString());
                    if (mapped != null) mappings.put(sub.getKey(), mapped);
                }
            }

            states.put(k, new StateDescription(mappings, new ModelParser.TextureState(1, 1, 1, 0, 0, 0, k)));
        }
    }

    public static AdditionalStates EMPTY() {
        return new AdditionalStates();
    }

    @Override
    public String toString() {
        return "AdditionalStates{" +
                "states=" + states +
                '}';
    }

    public record StateDescription(Map<String, String> boneTextureMappings, ModelParser.TextureState state) {
    }
}
