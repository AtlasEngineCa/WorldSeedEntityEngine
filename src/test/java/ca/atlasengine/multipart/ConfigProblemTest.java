package ca.atlasengine.multipart;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** What the console says when something is set up wrong. */
class ConfigProblemTest {
    private final List<String> logged = new ArrayList<>();
    private final Logger logger = Logger.getLogger(ConfigProblem.class.getName());
    private final Handler handler = new Handler() {
        @Override public void publish(LogRecord line) { logged.add(line.getMessage()); }
        @Override public void flush() {}
        @Override public void close() {}
    };

    @BeforeEach void listen() { logger.addHandler(handler); }
    @AfterEach void stop() { logger.removeHandler(handler); }

    @Test
    void aBadPropertyIsReportedAndTheDefaultUsed() {
        System.setProperty("wsee.gpu.test", "many");
        try {
            assertEquals(64, ConfigProblem.number("wsee.gpu.test", 64, 0));
            assertEquals(3, ConfigProblem.whole("wsee.gpu.test", 3, 1));
            System.setProperty("wsee.gpu.test", "-5");
            assertEquals(3, ConfigProblem.whole("wsee.gpu.test", 3, 1));
            System.setProperty("wsee.gpu.test", "12");
            assertEquals(12, ConfigProblem.whole("wsee.gpu.test", 3, 1));
            assertEquals(3, logged.size(), logged.toString());
            assertTrue(logged.getFirst().contains("-Dwsee.gpu.test=many is not valid: expected a number of at least 0. Using the default, 64."), logged.getFirst());
            if (System.getenv("NO_COLOR") == null) assertTrue(logged.getFirst().startsWith("\u001B[31m") && logged.getFirst().endsWith("\u001B[0m"));
            ConfigProblem.checkProperties();
            ConfigProblem.checkProperties();
            assertEquals(1, logged.stream().filter(line -> line.contains("-Dwsee.gpu.test is not a WSEE setting")).count());
        } finally {
            System.clearProperty("wsee.gpu.test");
        }
    }

    @Test
    void aMissingOrDamagedPackIsReported(@TempDir Path directory) throws IOException {
        assertThrows(IOException.class, () -> ModelEngine.loadPack(directory));
        assertEquals(1, logged.stream().filter(line -> line.contains("was not loaded") && line.contains(directory.toString())).count(), logged.toString());
        Path index = Files.writeString(directory.resolve("render-pack.json"), "{\"version\": 7}");
        assertThrows(IllegalArgumentException.class, () -> ModelEngine.loadRenderPack(index));
        assertTrue(logged.getLast().contains("Unsupported render-pack index"), logged.toString());
    }
}
