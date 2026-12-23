package com.screenshots.catalog.service;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Locale;

/** Disposable, best-effort local PNG cache. One application instance owns the directory. */
final class ThumbnailDiskCache {
    private static final long MAX_ENTRY_BYTES = 4L * 1024 * 1024;
    private static final String PATTERN = "v1-[a-f0-9]{64}-[0-9]{2,3}\\.png";
    private final Path directory;
    private final long budget;

    ThumbnailDiskCache(Path directory, long budget) {
        this.directory = directory.toAbsolutePath().normalize();
        this.budget = budget;
    }

    private Path entry(String hash, int dimension) {
        return directory.resolve("v1-" + hash.toLowerCase(Locale.ROOT) + "-" + dimension + ".png");
    }

    synchronized byte[] read(String hash, int dimension) {
        Path file = entry(hash, dimension);
        try {
            if (Files.isSymbolicLink(directory) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(file) > MAX_ENTRY_BYTES) return null;
            byte[] bytes;
            try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                bytes = in.readNBytes((int) MAX_ENTRY_BYTES + 1);
            }
            if (bytes.length > MAX_ENTRY_BYTES || bytes.length < 8
                    || bytes[0] != (byte) 137 || bytes[1] != 80 || bytes[2] != 78 || bytes[3] != 71) return null;
            try { Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis())); }
            catch (IOException ignored) { }
            return bytes;
        } catch (IOException | SecurityException e) {
            return null;
        }
    }

    synchronized void write(String hash, int dimension, byte[] bytes) {
        if (bytes.length > MAX_ENTRY_BYTES || bytes.length > budget) return;
        Path temp = null;
        try {
            Files.createDirectories(directory);
            if (Files.isSymbolicLink(directory)) return;
            // Evict first so normal successful writes stay within the configured budget.
            prune(budget - bytes.length);
            temp = Files.createTempFile(directory, "thumbnail-", ".tmp");
            Files.write(temp, bytes);
            Files.move(temp, entry(hash, dimension), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | SecurityException ignored) {
            // Cache failure must not prevent serving a freshly generated thumbnail.
        } finally {
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
        }
    }

    private void prune(long target) throws IOException {
        record Entry(Path path, long size, FileTime touched) {}
        var entries = new ArrayList<Entry>();
        long total = 0;
        try (var stream = Files.newDirectoryStream(directory)) {
            for (Path file : stream) {
                if (!file.getFileName().toString().matches(PATTERN)
                        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                long size = Files.size(file);
                entries.add(new Entry(file, size, Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS)));
                total += size;
            }
        }
        entries.sort(Comparator.comparing(Entry::touched));
        for (Entry entry : entries) {
            if (total <= target) break;
            if (Files.deleteIfExists(entry.path())) total -= entry.size();
        }
    }
}
