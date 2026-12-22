package com.screenshots.catalog.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.io.IOException;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ScreenshotFileAccessTest {
    @TempDir Path temp;

    @Test void emptyConfiguredRootsFailClosed() throws IOException {
        Path file = Files.writeString(temp.resolve("image.png"), "data");
        assertThrows(IOException.class, () -> new ScreenshotFileAccess(List.of()).openImage(file));
        try (var stream = ScreenshotFileAccess.standalone().openImage(file)) {
            assertNotEquals(-1, stream.read());
        }
    }

    @Test void rejectsOutsideRoot() throws IOException {
        Path root = Files.createDirectory(temp.resolve("allowed"));
        Path outside = Files.writeString(temp.resolve("outside.png"), "data");
        var access = new ScreenshotFileAccess(List.of(root));
        assertThrows(IOException.class, () -> access.openImage(outside));
    }

    @Test void rejectsNonImage() throws IOException {
        Path file = Files.writeString(temp.resolve("fake.png"), "not an image");
        var access = new ScreenshotFileAccess(List.of(temp));
        assertThrows(IOException.class, () -> access.readImage(file));
    }

    @Test void rejectsOversizedSidecar() throws IOException {
        Path file = Files.write(temp.resolve("image.json"), new byte[2 * 1024 * 1024 + 1]);
        var access = new ScreenshotFileAccess(List.of(temp));
        assertThrows(IOException.class, () -> access.openSidecar(file));
    }
}
