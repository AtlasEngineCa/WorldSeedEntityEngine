package ca.atlasengine.gradle;

import org.gradle.api.InvalidUserDataException;
import org.gradle.api.NamedDomainObjectContainer;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.file.Directory;
import org.gradle.api.plugins.ExtensionAware;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.reflect.TypeOf;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.jvm.toolchain.JavaToolchainService;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Plugin {@code ca.atlasengine.wsee}.
 * <ul>
 *   <li>{@code wseeCompileModels} compiles the {@code .bbmodel} files with {@code PackBuilder}.</li>
 *   <li>{@code wseeGpuPack} builds the GPU resource pack and render index from them.</li>
 *   <li>With the {@code java} plugin, {@code wseeGenerateModels} generates the {@code Models} class of
 *       name constants and adds it to the main source set.</li>
 * </ul>
 */
public final class WSEEPlugin implements Plugin<Project> {
    static final String GROUP = "wsee";

    @Override
    public void apply(Project project) {
        WSEEExtension extension = project.getExtensions().create("wsee", WSEEExtension.class);
        Provider<Directory> folder = project.getLayout().getProjectDirectory().dir(
                project.getProviders().gradleProperty("wsee.models").orElse("src/main/assets/bbmodels"));
        NamedDomainObjectContainer<WSEEModel> models = models(project, folder);
        // An extension, not a property: the Kotlin DSL writes accessors only for containers that are extensions.
        ((ExtensionAware) extension).getExtensions().add(
                new TypeOf<NamedDomainObjectContainer<WSEEModel>>() { }, "models", models);
        extension.getMaxInstances().convention(64);
        extension.getScale().convention(1.0);
        extension.getPython().convention("python3");
        extension.getOutput().convention(project.getLayout().getBuildDirectory().dir("wsee"));
        extension.getConstantsPackage().convention("wsee");
        extension.getConstantsClass().convention("Models");

        TaskProvider<CompileModelsTask> compile = project.getTasks().register("wseeCompileModels", CompileModelsTask.class, task -> {
            task.setGroup(GROUP);
            task.setDescription("Compiles the .bbmodel files into model data and resource pack assets.");
            task.getModels().set(folder);
            task.getPackTemplate().set(extension.getPackTemplate());
            task.getAssets().set(extension.getOutput().dir("assets"));
        });

        project.getTasks().register("wseeGpuPack", GpuPackTask.class, task -> {
            task.setGroup(GROUP);
            task.setDescription("Builds the GPU resource pack (resource-pack.zip, render-pack.json and mappings).");
            task.getAssets().set(compile.flatMap(CompileModelsTask::getAssets));
            task.getGpuModels().set(project.provider(() -> ids(models, WSEEModel.Tier.SHADER, WSEEModel.Tier.MAP)));
            task.getCpuModels().set(project.provider(() -> ids(models, WSEEModel.Tier.CPU)));
            task.getChannels().set(extension.getMaxInstances());
            task.getShaderModels().set(project.provider(() -> ids(models, WSEEModel.Tier.SHADER)));
            task.getMaxInstances().set(project.provider(() -> models.stream().filter(model -> model.getMaxInstances().isPresent())
                    .collect(Collectors.toMap(WSEEModel::getId, model -> model.getMaxInstances().get()))));
            task.getScale().set(extension.getScale());
            task.getPython().set(extension.getPython());
            task.getClientJar().set(extension.getClientJar());
            task.getOffline().set(project.getGradle().getStartParameter().isOffline());
            task.getCache().set(project.getGradle().getGradleUserHomeDir().toPath().resolve("caches/wsee").toFile());
            task.getPack().set(extension.getOutput().dir("gpu-pack"));
        });

        project.getPlugins().withId("java", plugin -> {
            JavaToolchainService toolchains = project.getExtensions().getByType(JavaToolchainService.class);
            JavaPluginExtension java = project.getExtensions().getByType(JavaPluginExtension.class);
            compile.configure(task -> {
                task.getClasspath().from(project.getConfigurations().getByName("runtimeClasspath"));
                task.getLauncher().convention(toolchains.launcherFor(java.getToolchain()));
            });
            TaskProvider<GenerateModelsTask> generate = project.getTasks().register("wseeGenerateModels", GenerateModelsTask.class, task -> {
                task.setGroup(GROUP);
                task.setDescription("Generates the Models class: constants for every model's ID, animations, bones and states.");
                task.getModels().set(folder);
                task.getModelFiles().from(project.fileTree(folder)
                        .matching(files -> files.include("**/*.bbmodel", "**/*.bbmodel.states")));
                task.getPackageName().set(extension.getConstantsPackage());
                task.getClassName().set(extension.getConstantsClass());
                task.getSources().set(project.getLayout().getBuildDirectory().dir("generated/sources/wsee/java/main"));
            });
            java.getSourceSets().getByName("main").getJava().srcDir(generate.flatMap(GenerateModelsTask::getSources));
        });
    }

    /** One element for each file, with the names of the generated {@code Models} class: {@code Models.GemGolem} is {@code gemGolem}. */
    private static NamedDomainObjectContainer<WSEEModel> models(Project project, Provider<Directory> folder) {
        List<String> ids = project.getProviders().of(ModelIds.class, source -> source.getParameters().getDirectory().set(folder)).get();
        Map<String, String> names = new TreeMap<>();
        ModelsSource.classNames(ids, "Models").forEach((id, name) ->
                names.put(name.substring(0, 1).toLowerCase(Locale.ROOT) + name.substring(1), id));
        NamedDomainObjectContainer<WSEEModel> models = project.getObjects().domainObjectContainer(WSEEModel.class, name -> {
            if (!names.containsKey(name))
                throw new InvalidUserDataException("No model '" + name + "' in " + folder.get() + ". Models: " + String.join(", ", names.keySet()));
            return project.getObjects().newInstance(WSEEModel.class, name, names.get(name));
        });
        names.keySet().forEach(models::create);
        return models;
    }

    private static List<String> ids(NamedDomainObjectContainer<WSEEModel> models, WSEEModel.Tier... tiers) {
        return models.stream().filter(model -> List.of(tiers).contains(model.getTier().get())).map(WSEEModel::getId).sorted().toList();
    }

    /** The WSEE version this plugin was built with. */
    static String version() {
        Properties properties = new Properties();
        try (InputStream stream = WSEEPlugin.class.getResourceAsStream("wsee.properties")) {
            if (stream == null) throw new IllegalStateException("wsee.properties is missing from the plugin jar");
            properties.load(stream);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return properties.getProperty("version");
    }
}
