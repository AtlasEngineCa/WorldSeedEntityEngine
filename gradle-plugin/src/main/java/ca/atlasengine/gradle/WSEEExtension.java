package ca.atlasengine.gradle;

import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;

/**
 * Configuration of the {@code ca.atlasengine.wsee} plugin: {@code wsee { ... }}. The plugin adds {@code models { ... }}
 * to it, with one {@link WSEEModel} for each {@code .bbmodel} file. The folder is {@code src/main/assets/bbmodels}, or
 * the Gradle property {@code wsee.models}: Gradle needs it before it reads the build script.
 */
public interface WSEEExtension {
    /**
     * The most GPU instances of each model in one world (1..1024). Default 64. {@link WSEEModel#getMaxInstances()} sets
     * it for one model. The pack holds an entry for every instance, and each client loads all of them, used or not.
     */
    Property<Integer> getMaxInstances();

    /** Compiled model scale. Default 1. */
    Property<Double> getScale();

    /**
     * Optional directory copied into {@code assets/resourcepack} before the models are compiled,
     * e.g. {@code pack.png}. The GPU pack gets the same files, except {@code pack.mcmeta}.
     */
    DirectoryProperty getPackTemplate();

    /** Python 3 executable. Default {@code python3}. */
    Property<String> getPython();

    /** Minecraft client jar to take the vanilla shaders from. Default: the local launcher's, else downloaded. */
    RegularFileProperty getClientJar();

    /** Package of the generated name constants. Default {@code wsee}, so the class is {@code wsee.Models}. */
    Property<String> getConstantsPackage();

    /** Simple name of the generated name constants class. Default {@code Models}. */
    Property<String> getConstantsClass();

    /** Output directory. Default {@code build/wsee}; holds {@code assets/} and {@code gpu-pack/}. */
    DirectoryProperty getOutput();
}
