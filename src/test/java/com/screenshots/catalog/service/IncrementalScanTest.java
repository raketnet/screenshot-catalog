package com.screenshots.catalog.service;

import com.screenshots.catalog.db.DatabaseConfig;
import com.screenshots.catalog.repository.ScreenshotRepository;
import com.screenshots.catalog.security.ScreenshotFileAccess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.UUID;
import javax.imageio.ImageIO;
import static org.junit.jupiter.api.Assertions.*;

class IncrementalScanTest {
    @TempDir Path temp;

    @Test
    void rescansSidecarsAndChangedContentAndSupportsFullScan() throws Exception {
        var db = new DatabaseConfig("jdbc:h2:mem:incremental-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        var repository = new ScreenshotRepository(db.dataSource());
        var scanner = new ScreenshotScanService(repository, new ScreenshotFileAccess(java.util.List.of(temp)));
        Path window = Files.createDirectories(temp.resolve("Release_1/Auth/Login"));
        Path image = window.resolve("screen.png");
        Path sidecar = window.resolve("screen.json");
        var pixels = new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB);
        ImageIO.write(pixels, "png", image.toFile());
        Files.writeString(sidecar, "{\"theme\":\"day\"}");
        assertEquals(1, scanner.scanRepository(temp).imported());
        var original = repository.findByRelease("1").getFirst();
        Files.writeString(sidecar, "{\"theme\":\"night\"}");
        assertEquals(1, scanner.scanRepository(temp).imported());
        assertEquals("night", repository.findMetadata(original.id()).orElseThrow().theme());
        Files.delete(sidecar);
        scanner.scanRepository(temp);
        assertTrue(repository.findMetadata(original.id()).isEmpty());
        pixels.setRGB(0, 0, 0xffffff);
        ImageIO.write(pixels, "png", image.toFile());
        scanner.scanRepository(temp);
        var changed = repository.findByRelease("1").getFirst();
        assertEquals(original.id(), changed.id());
        assertNotEquals(original.sha256(), changed.sha256());
        assertEquals(1, scanner.scanRepository(temp, null, true).imported());
        assertEquals(changed.sha256(), repository.findByRelease("1").getFirst().sha256());
    }
}
