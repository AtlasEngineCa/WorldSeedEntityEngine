package ca.atlasengine.gradle;

import org.gradle.api.Named;
import org.gradle.api.provider.Property;

import javax.inject.Inject;

/** One {@code .bbmodel} file in {@code wsee { models { ... } }}. The default is a GPU model stored in its maps (tier 2). */
public abstract class WSEEModel implements Named {
    enum Tier {SHADER, MAP, CPU, NONE}

    private final String name;
    private final String id;

    @Inject
    public WSEEModel(String name, String id) {
        this.name = name;
        this.id = id;
        getTier().convention(Tier.MAP);
    }

    abstract Property<Tier> getTier();

    /** The generated class name with a small first letter: {@code gem_golem.bbmodel} is {@code gemGolem}. */
    @Override
    public String getName() {
        return name;
    }

    /** The model ID: the path of the file in the models folder. */
    public String getId() {
        return id;
    }

    /** The most GPU instances of this model in one world (1..1024). Default {@link WSEEExtension#getMaxInstances()}. */
    public abstract Property<Integer> getMaxInstances();

    /** Tier 1: compiled into the pack's shaders. For models that appear in crowds; each one adds to first load time. */
    public void shader() {
        getTier().set(Tier.SHADER);
    }

    /** Tier 3: in the pack for {@code RenderMode.CPU} only. */
    public void cpu() {
        getTier().set(Tier.CPU);
    }

    /** Leaves the model out of the GPU pack. */
    public void exclude() {
        getTier().set(Tier.NONE);
    }
}
