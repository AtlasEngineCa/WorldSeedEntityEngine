package ca.atlasengine.gradle;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.InputDirectory;
import org.gradle.api.tasks.Nested;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.jvm.toolchain.JavaLauncher;
import org.gradle.process.ExecOperations;
import org.gradle.work.DisableCachingByDefault;

import javax.inject.Inject;
import java.io.File;

/** Runs {@code PackBuilder} over the {@code .bbmodel} directory. */
@DisableCachingByDefault(because = "Compiling the models is fast and the output is large")
public abstract class CompileModelsTask extends DefaultTask {
    /** Directory of {@code .bbmodel} files. */
    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getModels();

    /** Optional files copied into the resource pack before the models are compiled. */
    @Optional
    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getPackTemplate();

    /** Classpath holding WorldSeedEntityEngine and Minestom. */
    @Classpath
    public abstract ConfigurableFileCollection getClasspath();

    /** JVM that runs {@code PackBuilder}: the project's Java toolchain. Default: the Gradle JVM. */
    @Nested
    @Optional
    public abstract Property<JavaLauncher> getLauncher();

    /** Receives {@code resourcepack/}, {@code models/} and {@code model_mappings.json}. */
    @OutputDirectory
    public abstract DirectoryProperty getAssets();

    @Inject
    protected abstract ExecOperations getExec();

    @Inject
    protected abstract FileSystemOperations getFiles();

    @TaskAction
    void compile() {
        if (getClasspath().isEmpty())
            throw new GradleException("wseeCompileModels needs WorldSeedEntityEngine and Minestom on the runtime "
                    + "classpath: apply the java plugin and add both as dependencies.");
        File assets = getAssets().get().getAsFile();
        getFiles().delete(spec -> spec.delete(assets));
        if (getPackTemplate().isPresent())
            getFiles().copy(spec -> spec.from(getPackTemplate()).into(new File(assets, "resourcepack")));
        getExec().javaexec(spec -> {
            spec.getMainClass().set("ca.atlasengine.resourcepack.PackBuilder");
            spec.classpath(getClasspath());
            if (getLauncher().isPresent())
                spec.setExecutable(getLauncher().get().getExecutablePath().getAsFile().getAbsolutePath());
            spec.args(getModels().get().getAsFile().getAbsolutePath(), assets.getAbsolutePath());
        });
    }
}
