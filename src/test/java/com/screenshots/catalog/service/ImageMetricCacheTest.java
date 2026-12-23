package com.screenshots.catalog.service;

import com.screenshots.catalog.model.Screenshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;

class ImageMetricCacheTest {
    @TempDir Path temp;

    private Screenshot shot(long id, Path path) throws Exception {
        byte[] bytes = Files.readAllBytes(path);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        return new Screenshot(id, "1", "Auth", "Login", null, path.getFileName().toString(),
                path.toString(), 32, 32, bytes.length, hash, 0L, LocalDateTime.now());
    }

    @Test
    void reusesScalarResultsButRejectsChangedFiles() throws Exception {
        Path left = Files.writeString(temp.resolve("left.png"), "left");
        Path right = Files.writeString(temp.resolve("right.png"), "right");
        var calls = new AtomicInteger();
        var service = new ImageDiffService() {
            @Override
            protected DiffResult computeMetrics(Path a, Path b) {
                calls.incrementAndGet();
                return new DiffResult(true, 12.0, 0, 100.0, 0.9,
                        new java.awt.image.BufferedImage(1, 1, 2), null);
            }
        };
        var l = shot(1, left);
        var r = shot(2, right);
        assertNull(service.metrics(l, r).diffImage());
        assertEquals(12.0, service.metrics(l, r).pixelDifferencePercentage());
        assertEquals(1, calls.get());
        Files.writeString(right, "changed");
        assertThrows(IOException.class, () -> service.metrics(l, r));
        service.metrics(l, shot(2, right));
        assertEquals(2, calls.get());
    }
}
