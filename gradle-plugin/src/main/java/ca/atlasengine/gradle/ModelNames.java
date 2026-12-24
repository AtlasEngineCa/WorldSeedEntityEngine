package ca.atlasengine.gradle;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The names in one {@code .bbmodel} that server code refers to by string. Mirrors what
 * {@code PackBuilder} emits: animations by name, one bone per outliner group and locator.
 */
record ModelNames(Set<String> animations, Set<String> bones, Set<String> states) {

    /**
     * @param bbmodel the {@code .bbmodel} JSON
     * @param states  the optional {@code .bbmodel.states} JSON next to it, or null
     */
    static ModelNames read(String bbmodel, String states) {
        Map<?, ?> model = object(Json.parse(bbmodel));
        if (model == null) throw new IllegalArgumentException("Not a JSON object");

        Set<String> animations = new LinkedHashSet<>();
        for (Object animation : list(model.get("animations"))) {
            Map<?, ?> entry = object(animation);
            if (entry != null && entry.get("name") instanceof String name) animations.add(name);
        }

        // Format 5 keeps bone names in "groups"; the outliner then only holds uuid stubs.
        Map<String, Map<?, ?>> groups = new HashMap<>();
        for (Object group : list(model.get("groups"))) {
            Map<?, ?> entry = object(group);
            if (entry != null && entry.get("uuid") instanceof String uuid) groups.put(uuid, entry);
        }
        Map<String, String> locators = new HashMap<>();
        for (Object element : list(model.get("elements"))) {
            Map<?, ?> entry = object(element);
            if (entry == null || !"locator".equals(entry.get("type"))) continue;
            if (entry.get("uuid") instanceof String uuid)
                locators.put(uuid, entry.get("name") instanceof String name ? name : uuid);
        }
        Set<String> bones = new LinkedHashSet<>();
        for (Object node : list(model.get("outliner"))) bones(node, groups, locators, bones);

        Set<String> stateNames = new LinkedHashSet<>();
        stateNames.add("normal");
        stateNames.add("hit");
        Map<?, ?> extra = states == null ? null : object(Json.parse(states));
        if (extra != null) for (Object key : extra.keySet()) stateNames.add((String) key);
        return new ModelNames(animations, bones, stateNames);
    }

    private static void bones(Object node, Map<String, Map<?, ?>> groups, Map<String, String> locators,
                              Set<String> bones) {
        if (node instanceof String id) {
            if (locators.containsKey(id)) bones.add(locators.get(id));
            return;
        }
        Map<?, ?> group = object(node);
        if (group == null) return;
        Object name = group.get("name");
        if (name == null && group.get("uuid") instanceof String uuid) {
            Map<?, ?> data = groups.get(uuid);
            name = data != null && data.get("name") != null ? data.get("name") : uuid;
        }
        if (name instanceof String text) bones.add(text);
        for (Object child : list(group.get("children"))) bones(child, groups, locators, bones);
    }

    /** Java constant names for the given names, in order, made unique. */
    static List<String> constants(Set<String> names) {
        List<String> result = new ArrayList<>();
        Set<String> used = new LinkedHashSet<>();
        used.add("VALUES"); // the generated list behind values()
        for (String name : names) {
            String base = constant(name), candidate = base;
            for (int suffix = 2; !used.add(candidate); suffix++) candidate = base + "_" + suffix;
            result.add(candidate);
        }
        return result;
    }

    /** ASCII letters, digits and {@code _} only, so the generated source compiles in any file encoding. */
    static boolean word(char c) {
        return c < 0x80 && (Character.isLetterOrDigit(c) || c == '_');
    }

    static String constant(String name) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!word(c)) {
                if (!result.isEmpty() && result.charAt(result.length() - 1) != '_') result.append('_');
                continue;
            }
            // camelCase and digit boundaries become underscores: idleExtended -> IDLE_EXTENDED.
            if (Character.isUpperCase(c) && i > 0 && Character.isLowerCase(name.charAt(i - 1))) result.append('_');
            result.append(Character.toUpperCase(c));
        }
        while (!result.isEmpty() && result.charAt(result.length() - 1) == '_') result.setLength(result.length() - 1);
        // "_" alone is a Java keyword
        if (result.isEmpty()) return "UNNAMED";
        if (!Character.isJavaIdentifierStart(result.charAt(0))) result.insert(0, '_');
        return result.toString();
    }

    private static Map<?, ?> object(Object value) {
        return value instanceof Map<?, ?> map ? map : null;
    }

    private static List<?> list(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }
}
