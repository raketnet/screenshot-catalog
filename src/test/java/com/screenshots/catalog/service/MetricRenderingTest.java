package com.screenshots.catalog.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import static org.junit.jupiter.api.Assertions.*;

class MetricRenderingTest {
    @TempDir Path temp;

    @Test
    void metricsMatchRenderedDiffWithoutAllocatingOutput() throws Exception {
        Path a = temp.resolve("a.png"), b = temp.resolve("b.png");
        var image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB);
        ImageIO.write(image, "png", a.toFile());
        image.setRGB(1, 1, 0xffffff);
        ImageIO.write(image, "png", b.toFile());
        var service = new ImageDiffService();
        var metrics = service.computeMetrics(a, b);
        var rendered = service.diff(a, b);
        assertNull(metrics.diffImage());
        assertNotNull(rendered.diffImage());
        assertEquals(rendered.pixelDifferencePercentage(), metrics.pixelDifferencePercentage());
        assertEquals(rendered.ssimScore(), metrics.ssimScore());
        assertEquals(rendered.pHashDistance(), metrics.pHashDistance());
        rendered.diffImage().flush();
    }
}
