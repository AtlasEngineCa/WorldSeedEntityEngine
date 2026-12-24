package ca.atlasengine.gradle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelsSourceTest {
    private static final Path MODELS = Path.of(System.getProperty("wsee.models"));

    @TempDir
    Path directory;

    private record Result(boolean success, List<String> errors, Path classes) {
    }

    /** Compiles the generated class for {@code models} together with the given user sources. */
    private Result compile(Path models, String... sources) throws Exception {
        Path generated = Files.createDirectories(directory.resolve("generated/demo")).resolve("Models.java");
        List<Path> files = new ArrayList<>(List.of(
                Files.writeString(generated, ModelsSource.generate(models, "demo", "Models"))));
        for (int i = 0; i < sources.length; i += 2)
            files.add(Files.writeString(directory.resolve(sources[i]), sources[i + 1]));
        Path classes = Files.createDirectories(directory.resolve("classes"));

        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = compiler.getStandardFileManager(diagnostics, null, null)) {
            boolean success = compiler.getTask(null, manager, diagnostics, List.of("-d", classes.toString()), null,
                    manager.getJavaFileObjectsFromPaths(files)).call();
            return new Result(success, diagnostics.getDiagnostics().stream()
                    .filter(d -> d.getKind() == Diagnostic.Kind.ERROR).map(d -> d.getMessage(null)).toList(), classes);
        }
    }

    /** The models of the repository, with one of them in a folder as well: that makes its ID a path. */
    private Path modelsAndANestedOne() throws IOException {
        Path models = Files.createDirectories(directory.resolve("all"));
        try (var files = Files.list(MODELS)) {
            for (Path file : files.filter(Files::isRegularFile).toList())
                Files.copy(file, models.resolve(file.getFileName()));
        }
        Files.copy(MODELS.resolve("ticktick.bbmodel"),
                Files.createDirectories(models.resolve("clockwork")).resolve("beetle.bbmodel"));
        return models;
    }

    @Test
    void everyModelGetsConstantsThatUserCodeCompilesAgainst() throws Exception {
        Path models = modelsAndANestedOne();
        Result result = compile(models, "Use.java", """
                package demo;
                class Use {
                    String walk = Models.GemGolem.Animation.WALK;
                    String bone = Models.GemGolem.Bone.ALL;
                    String nested = Models.Beetle.ID;
                    String state = Models.TuffGolem.State.ANIMATED_HEAD;
                }
                """);
        assertTrue(result.success(), result.errors().toString());

        try (var loader = new URLClassLoader(new java.net.URL[]{result.classes().toUri().toURL()})) {
            assertEquals("gem_golem.bbmodel", loader.loadClass("demo.Models$GemGolem").getField("ID").get(null));
            assertEquals("clockwork/beetle.bbmodel", loader.loadClass("demo.Models$Beetle").getField("ID").get(null));
            Class<?> animation = loader.loadClass("demo.Models$GemGolem$Animation");
            assertEquals("attack_near", animation.getField("ATTACK_NEAR").get(null));
            assertEquals(List.of("death", "extend", "retract", "attack_near", "attack", "walk",
                    "idle_retracted", "idle_extended"), animation.getMethod("values").invoke(null));
            assertEquals(List.of("normal", "hit"),
                    loader.loadClass("demo.Models$GemGolem$State").getMethod("values").invoke(null));
            assertEquals(ModelsSource.ids(models), loader.loadClass("demo.Models").getMethod("ids").invoke(null));
        }
    }

    @Test
    void unknownAnimationIsACompileError() throws Exception {
        Result result = compile(MODELS, "Use.java", """
                package demo;
                class Use { String a = Models.GemGolem.Animation.FLY; }
                """);
        assertFalse(result.success());
        assertTrue(result.errors().stream().anyMatch(error -> error.contains("FLY")), result.errors().toString());
    }

    @Test
    void awkwardAndClashingModelNamesStillCompile() throws Exception {
        Path models = directory.resolve("models");
        String model = "{\"animations\":[{\"name\":\"Walk Cycle!\"}],\"outliner\":[{\"name\":\"\u9aa8 */ }\"},{\"name\":\"..\"},{\"name\":\"class\"}]}";
        for (String id : List.of("Weird M\u00f6del (v2)/My Mob!.bbmodel", "a/boss.bbmodel", "b/boss.bbmodel",
                "animation.bbmodel", "Models.bbmodel", "2fast.bbmodel", "gem golem.bbmodel", "gem_golem.bbmodel")) {
            Path file = models.resolve(id);
            Files.createDirectories(file.getParent());
            Files.writeString(file, model);
        }
        var names = ModelsSource.classNames(ModelsSource.ids(models), "Models");
        assertEquals("MyMob", names.get("Weird M\u00f6del (v2)/My Mob!.bbmodel"));
        assertEquals("ABoss", names.get("a/boss.bbmodel"));
        assertEquals("BBoss", names.get("b/boss.bbmodel"));
        assertEquals("AnimationModel", names.get("animation.bbmodel"));
        assertEquals("ModelsModel", names.get("Models.bbmodel"));
        assertEquals("_2fast", names.get("2fast.bbmodel"));
        assertEquals(Set.of("GemGolem", "GemGolem2"), Set.of(names.get("gem golem.bbmodel"), names.get("gem_golem.bbmodel")));

        Result result = compile(models, "Use.java", """
                package demo;
                class Use { String a = Models.MyMob.Animation.WALK_CYCLE; }
                """);
        assertTrue(result.success(), result.errors().toString());
    }

    @Test
    void noModelsDirectoryGivesAnEmptyClass() throws Exception {
        assertTrue(compile(directory.resolve("missing")).success());
    }

    @Test
    void malformedModelNamesTheFile() throws Exception {
        Path models = Files.createDirectories(directory.resolve("bad"));
        Files.writeString(models.resolve("broken.bbmodel"), "{\"animations\":[");
        IOException error = assertThrows(IOException.class, () -> ModelsSource.generate(models, "demo", "Models"));
        assertTrue(error.getMessage().contains("broken.bbmodel"), error.getMessage());
    }

    @Test
    void constantNames() {
        assertEquals("IDLE_EXTENDED", ModelNames.constant("idleExtended"));
        assertEquals("ANIMATION_GOLEM_WALK", ModelNames.constant("animation.golem.walk"));
        assertEquals("_2ND_ARM", ModelNames.constant("2nd arm"));
        assertEquals("LEFT_LEG", ModelNames.constant("left-leg "));
        assertEquals("UNNAMED", ModelNames.constant("."));
        assertEquals("BRAS_GAUCHE", ModelNames.constant("Bras gauche \u00e9"));
        assertEquals(List.of("UNNAMED", "UNNAMED_2"), ModelNames.constants(new LinkedHashSet<>(List.of("..", "\u9aa8"))));
        assertEquals(List.of("ARM", "ARM_2", "ARM_3"),
                ModelNames.constants(new LinkedHashSet<>(List.of("arm", "Arm", "ARM"))));
    }

    @Test
    void readsFormat5GroupsAndLocators() {
        ModelNames names = ModelNames.read("""
                {"animations":[{"name":"wave"},{"length":1}],
                 "elements":[{"type":"locator","uuid":"L1","name":"hand_slot"},{"type":"cube","uuid":"C1"}],
                 "groups":[{"uuid":"G1","name":"body"},{"uuid":"G2","name":"arm \\"left\\""}],
                 "outliner":[{"uuid":"G1","children":["C1",{"uuid":"G2","children":["L1"]}]}]}
                """, "{\"angry\":{}}");
        assertEquals(Set.of("wave"), names.animations());
        assertEquals(List.of("body", "arm \"left\"", "hand_slot"), List.copyOf(names.bones()));
        assertEquals(List.of("normal", "hit", "angry"), List.copyOf(names.states()));
    }
}
