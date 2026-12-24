package ca.atlasengine.gradle;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.IgnoreEmptyDirectories;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

import javax.lang.model.SourceVersion;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Generates the {@code Models} class: constants for the ID, animations, bones and texture
 * states of every {@code .bbmodel}, so a name that no longer exists is a compile error.
 */
@CacheableTask
public abstract class GenerateModelsTask extends DefaultTask {
    /** Directory of {@code .bbmodel} files; it does not have to exist. */
    @Internal
    public abstract DirectoryProperty getModels();

    /** The model files, which is what the output depends on. */
    @InputFiles
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getModelFiles();

    /** Package of the generated class. */
    @Input
    public abstract Property<String> getPackageName();

    /** Simple name of the generated class. */
    @Input
    public abstract Property<String> getClassName();

    @OutputDirectory
    public abstract DirectoryProperty getSources();

    @TaskAction
    void generate() throws IOException {
        String packageName = getPackageName().get(), className = getClassName().get();
        if (!packageName.isEmpty() && !SourceVersion.isName(packageName))
            throw new GradleException("wsee.constantsPackage '" + packageName + "' is not a valid package name");
        if (!SourceVersion.isIdentifier(className) || SourceVersion.isKeyword(className))
            throw new GradleException("wsee.constantsClass '" + className + "' is not a valid class name");

        Path output = getSources().get().getAsFile().toPath();
        if (Files.exists(output)) {
            try (Stream<Path> old = Files.walk(output)) {
                for (Path path : old.sorted(Comparator.reverseOrder()).toList())
                    if (!path.equals(output)) Files.delete(path);
            }
        }
        String source;
        try {
            source = ModelsSource.generate(getModels().get().getAsFile().toPath(), packageName, className);
        } catch (IOException e) {
            throw new GradleException(e.getMessage(), e);
        }
        Path file = output.resolve(packageName.replace('.', '/')).resolve(className + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source, StandardCharsets.UTF_8);
    }
}
