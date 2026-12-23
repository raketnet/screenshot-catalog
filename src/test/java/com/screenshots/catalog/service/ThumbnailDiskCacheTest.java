package com.screenshots.catalog.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class ThumbnailDiskCacheTest {
    @TempDir Path temp;

    @Test
    void persistsAcrossInstancesAndEvictsWithinBudget() {
        byte[] png = {(byte)137,80,78,71,13,10,26,10};
        String a = "a".repeat(64), b = "b".repeat(64);
        var cache = new ThumbnailDiskCache(temp, 8);
        cache.write(a, 480, png);
        assertArrayEquals(png, new ThumbnailDiskCache(temp, 8).read(a, 480));
        cache.write(b, 480, png);
        assertNull(cache.read(a, 480));
        assertArrayEquals(png, cache.read(b, 480));
    }
}
