package ca.atlasengine.multipart.performance;

import net.minestom.server.MinecraftServer;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.item.Material;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelEngine;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;

/** Shared setup for tests and harnesses that use a generated pack. */
public final class TestFixtures {
    private TestFixtures() {}

    /** A model with no behaviour of its own. */
    public static final class Model extends GenericModelImpl {
        private final String id;
        public Model(String id) { this.id = id; }
        @Override public String getId() { return id; }
        /** Runs whenever the model is about to be drawn, when its bones are as this tick animated them. */
        public Runnable beforeDraw;
        @Override public void draw() { if (beforeDraw != null) beforeDraw.run(); super.draw(); }
    }

    /** Loads {@code directory/mappingsFile} with its generated models in {@code directory/models}. */
    public static void loadMappings(Path directory, String mappingsFile) throws IOException {
        ModelEngine.loadMappings(new StringReader(Files.readString(directory.resolve(mappingsFile))), directory.resolve("models"));
    }

    /** Selects the fixture model material, then loads {@code directory/mappingsFile}. */
    public static void loadModels(Path directory, String mappingsFile) throws IOException {
        ModelEngine.setModelMaterial(Material.MAGMA_CREAM);
        loadMappings(directory, mappingsFile);
    }

    /** Creates an instance with chunk (0, 0) loaded. */
    public static InstanceContainer loadedInstance() {
        var instance = MinecraftServer.getInstanceManager().createInstanceContainer();
        instance.loadChunk(0, 0).join();
        return instance;
    }
}
