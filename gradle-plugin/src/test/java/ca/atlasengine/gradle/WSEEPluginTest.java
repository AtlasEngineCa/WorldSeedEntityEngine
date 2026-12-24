package ca.atlasengine.gradle;

import org.gradle.api.InvalidUserDataException;
import org.gradle.api.NamedDomainObjectContainer;
import org.gradle.api.Project;
import org.gradle.api.plugins.ExtensionAware;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WSEEPluginTest {
    private static Project project(boolean java) {
        Project project = ProjectBuilder.builder().build();
        if (java) project.getPluginManager().apply("java");
        project.getPluginManager().apply("ca.atlasengine.wsee");
        return project;
    }

    @Test
    void registersTasksAndDefaults() {
        Project project = project(true);
        assertInstanceOf(CompileModelsTask.class, project.getTasks().getByName("wseeCompileModels"));
        GpuPackTask pack = assertInstanceOf(GpuPackTask.class, project.getTasks().getByName("wseeGpuPack"));
        assertEquals(64, pack.getChannels().get());
        assertEquals(List.of(), pack.getShaderModels().get());
        assertEquals(Map.of(), pack.getMaxInstances().get());
        assertEquals("python3", pack.getPython().get());
        assertEquals(project.file("build/wsee/gpu-pack"), pack.getPack().get().getAsFile());
        assertTrue(pack.getTaskDependencies().getDependencies(pack).contains(project.getTasks().getByName("wseeCompileModels")));

        CompileModelsTask compile = (CompileModelsTask) project.getTasks().getByName("wseeCompileModels");
        assertEquals(project.file("src/main/assets/bbmodels"), compile.getModels().get().getAsFile());
    }

    @Test
    @SuppressWarnings("unchecked")
    void everyFileIsAModelToConfigure() throws Exception {
        Project project = ProjectBuilder.builder().build();
        for (String id : List.of("zombie.bbmodel", "gem_golem.bbmodel", "mobs/boss.bbmodel", "chest.bbmodel", "old.bbmodel")) {
            var file = project.file("src/main/assets/bbmodels/" + id).toPath();
            Files.createDirectories(file.getParent());
            Files.writeString(file, "{}");
        }
        project.getPluginManager().apply("ca.atlasengine.wsee");
        var wsee = (ExtensionAware) project.getExtensions().getByType(WSEEExtension.class);
        var models = (NamedDomainObjectContainer<WSEEModel>) wsee.getExtensions().getByName("models");
        assertEquals(Set.of("zombie", "gemGolem", "boss", "chest", "old"), models.getNames());

        models.named("zombie", WSEEModel::shader);
        models.named("zombie", model -> model.getMaxInstances().set(200));
        models.named("chest", WSEEModel::cpu);
        models.named("old", WSEEModel::exclude);
        GpuPackTask pack = (GpuPackTask) project.getTasks().getByName("wseeGpuPack");
        assertEquals(List.of("gem_golem.bbmodel", "mobs/boss.bbmodel", "zombie.bbmodel"), pack.getGpuModels().get());
        assertEquals(List.of("chest.bbmodel"), pack.getCpuModels().get());
        assertEquals(List.of("zombie.bbmodel"), pack.getShaderModels().get());
        assertEquals(Map.of("zombie.bbmodel", 200), pack.getMaxInstances().get());
        assertThrows(InvalidUserDataException.class, () -> models.create("dragon"));
    }

    @Test
    void generatedConstantsAreAMainSourceDirectory() {
        Project project = project(true);
        GenerateModelsTask generate = assertInstanceOf(GenerateModelsTask.class, project.getTasks().getByName("wseeGenerateModels"));
        assertEquals("wsee", generate.getPackageName().get());
        assertEquals("Models", generate.getClassName().get());

        var main = project.getExtensions().getByType(org.gradle.api.plugins.JavaPluginExtension.class).getSourceSets().getByName("main");
        assertTrue(main.getJava().getSrcDirs().contains(project.file("build/generated/sources/wsee/java/main")));
        var compile = project.getTasks().getByName("compileJava");
        assertTrue(compile.getTaskDependencies().getDependencies(compile).contains(generate));
    }

    @Test
    void appliesWithoutTheJavaPlugin() {
        Project project = project(false);
        assertNotNull(project.getTasks().findByName("wseeGpuPack"));
        assertNull(project.getTasks().findByName("wseeGenerateModels"));
        assertTrue(((CompileModelsTask) project.getTasks().getByName("wseeCompileModels")).getClasspath().isEmpty());
    }

    @Test
    void bundlesTheToolsWithoutMojangShaders() throws Exception {
        List<String> names = new ArrayList<>();
        try (var zip = new ZipInputStream(GpuPackTask.class.getResourceAsStream("wsee-tools.zip"))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) names.add(entry.getName());
        }
        assertTrue(names.containsAll(List.of("build_gpu_pack.py", "extract_vanilla_shaders.py", "requirements.txt", "protocol/map_palette.json",
                "vanilla-26.4/version.json")), names.toString());
        assertFalse(names.stream().anyMatch(name -> name.startsWith("vanilla-26.4/assets") || name.startsWith("test_")
                || name.endsWith(".glsl") || name.endsWith(".vsh") || name.endsWith(".fsh")), names.toString());
        assertFalse(WSEEPlugin.version().isBlank());
    }
}
