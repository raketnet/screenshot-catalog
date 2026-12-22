package com.screenshots.catalog.security;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.List;

/** Shared file policy for catalog reads. Revalidates paths on every access. */
public final class ScreenshotFileAccess {
    private static final long MAX_IMAGE_BYTES = 64L * 1024 * 1024;
    private static final long MAX_PIXELS = 16_000_000L;
    private static final long MAX_SIDECAR_BYTES = 2L * 1024 * 1024;
    private final List<Path> roots;
    private final boolean unrestricted;

    public ScreenshotFileAccess(List<Path> roots) {
        this(roots, false);
    }

    private ScreenshotFileAccess(List<Path> roots, boolean unrestricted) {
        this.roots = List.copyOf(roots);
        this.unrestricted = unrestricted;
    }

    /** For standalone image utilities and tests, without a configured root policy. */
    public static ScreenshotFileAccess standalone() {
        return new ScreenshotFileAccess(List.of(), true);
    }

    private Path validate(Path path, long limit) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        for (Path p = absolute; p != null; p = p.getParent()) {
            if (Files.isSymbolicLink(p)) throw new IOException("Symbolic links are not allowed");
        }
        Path real = absolute.toRealPath();
        if (!unrestricted && !AllowedRoots.contains(roots, real)) {
            throw new IOException("File is outside allowed roots");
        }
        if (!Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS) || Files.size(real) > limit) {
            throw new IOException("File is not a regular file or exceeds the size limit");
        }
        return real;
    }

    public Path validateImage(Path path) throws IOException {
        return validate(path, MAX_IMAGE_BYTES);
    }

    public InputStream openImage(Path path) throws IOException {
        return Files.newInputStream(validateImage(path), LinkOption.NOFOLLOW_LINKS);
    }

    public InputStream openSidecar(Path path) throws IOException {
        return Files.newInputStream(validate(path, MAX_SIDECAR_BYTES), LinkOption.NOFOLLOW_LINKS);
    }

    public BufferedImage readImage(Path path) throws IOException {
        try (InputStream input = openImage(path);
             ImageInputStream imageInput = ImageIO.createImageInputStream(input)) {
            if (imageInput == null) throw new IOException("Could not open image");
            var readers = ImageIO.getImageReaders(imageInput);
            if (!readers.hasNext()) throw new IOException("Unsupported image format");
            ImageReader reader = readers.next();
            try {
                reader.setInput(imageInput, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS) {
                    throw new IOException("Image exceeds pixel limit");
                }
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }
}
