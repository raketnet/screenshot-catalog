package com.screenshots.catalog.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Shared canonical containment policy. Unavailable configured roots fail closed. */
final class AllowedRoots {
    private AllowedRoots() {}

    static boolean contains(List<Path> roots, Path realPath) {
        for (Path root : roots) {
            try {
                Path canonical = root.toRealPath();
                if (Files.isDirectory(canonical) && realPath.startsWith(canonical)) return true;
            } catch (IOException | SecurityException ignored) {
                // A disconnected or inaccessible mount is not an allowed root for this request.
            }
        }
        return false;
    }
}
