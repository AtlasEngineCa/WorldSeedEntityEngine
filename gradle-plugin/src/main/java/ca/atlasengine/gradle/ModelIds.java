package ca.atlasengine.gradle;

import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.ValueSource;
import org.gradle.api.provider.ValueSourceParameters;

import javax.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/** Lists the models while the build is configured. As a value source, a new file invalidates the configuration cache. */
abstract class ModelIds implements ValueSource<List<String>, ModelIds.Parameters> {
    interface Parameters extends ValueSourceParameters {
        DirectoryProperty getDirectory();
    }

    @Inject
    public ModelIds() {
    }

    @Override
    public List<String> obtain() {
        try {
            return ModelsSource.ids(getParameters().getDirectory().get().getAsFile().toPath());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
