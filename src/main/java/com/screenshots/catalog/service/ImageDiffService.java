package com.screenshots.catalog.service;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;

/**
 * The image diffing layer: combines three complementary comparison signals
 * for two screenshots.
 *
 *  - pixelDifferencePercentage: exact pixel-level change. Only computed when
 *    dimensions match; very sensitive to any change, including harmless
 *    anti-aliasing/subpixel noise.
 *  - pHashSimilarityPercent: perceptual hash similarity. Survives resolution
 *    differences and minor rendering noise; good "does this look basically
 *    the same" signal, always computable.
 *  - ssimScore: structural similarity (0-1, 1 = identical structure). Good
 *    middle ground - more tolerant than raw pixel diff, more sensitive to
 *    real layout change than pHash. Approximate (right image is resized to
 *    match left) when dimensions differ.
 */
public class ImageDiffService {
    private final com.screenshots.catalog.security.ScreenshotFileAccess fileAccess;

    public ImageDiffService() {
        this(com.screenshots.catalog.security.ScreenshotFileAccess.standalone());
    }

    public ImageDiffService(com.screenshots.catalog.security.ScreenshotFileAccess fileAccess) {
        this.fileAccess = fileAccess;
    }

    public com.screenshots.catalog.security.ScreenshotFileAccess fileAccess() {
        return fileAccess;
    }

    private static final int METRIC_CACHE_CAPACITY = 4096;
    private record MetricKey(String leftHash, String rightHash) {}
    private final java.util.Map<MetricKey, DiffResult> metricsCache =
            new java.util.LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<MetricKey, DiffResult> eldest) {
                    return size() > METRIC_CACHE_CAPACITY;
                }
            };

    /**
     * Cache scalar metrics only, keyed by ordered indexed content hashes.
     * Validate current bytes before using or populating the cache.
     */
    public DiffResult metrics(com.screenshots.catalog.model.Screenshot left,
                              com.screenshots.catalog.model.Screenshot right) throws IOException {
        Path leftPath = Path.of(left.filePath());
        Path rightPath = Path.of(right.filePath());
        verifyContent(leftPath, left.sha256());
        verifyContent(rightPath, right.sha256());
        MetricKey key = new MetricKey(left.sha256(), right.sha256());
        synchronized (metricsCache) {
            DiffResult cached = metricsCache.get(key);
            if (cached != null) return cached;
        }
        DiffResult result = computeMetrics(leftPath, rightPath);
        // Reject ordinary concurrent edits before caching. This is not a filesystem snapshot.
        verifyContent(leftPath, left.sha256());
        verifyContent(rightPath, right.sha256());
        DiffResult scalar = new DiffResult(result.dimensionsMatch(), result.pixelDifferencePercentage(),
                result.pHashDistance(), result.pHashSimilarityPercent(), result.ssimScore(), null, result.note());
        synchronized (metricsCache) {
            metricsCache.put(key, scalar);
        }
        return scalar;
    }

    private void verifyContent(Path path, String expectedHash) throws IOException {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            try (var input = fileAccess.openImage(path);
                 var hashed = new java.security.DigestInputStream(input, digest)) {
                hashed.transferTo(java.io.OutputStream.nullOutputStream());
            }
            if (!java.util.HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(expectedHash)) {
                throw new IOException("Image has changed since indexing; rescan the dataset");
            }
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static final int CHANGE_THRESHOLD = 30; // per-pixel |dR|+|dG|+|dB| to count as "changed"

    public record DiffResult(
            boolean dimensionsMatch,
            Double pixelDifferencePercentage, // null when dimensions differ
            int pHashDistance,
            double pHashSimilarityPercent,
            double ssimScore,
            BufferedImage diffImage,          // null when dimensions differ
            String note
    ) {
    }

    public DiffResult diff(Path leftPath, Path rightPath) throws IOException {
        return analyze(leftPath, rightPath, true);
    }

    protected DiffResult computeMetrics(Path leftPath, Path rightPath) throws IOException {
        return analyze(leftPath, rightPath, false);
    }

    private DiffResult analyze(Path leftPath, Path rightPath, boolean render) throws IOException {
        BufferedImage left = fileAccess.readImage(leftPath);
        BufferedImage right = null;
        try {
            right = fileAccess.readImage(rightPath);
            return analyzeImages(left, right, render);
        } finally {
            if (left != null) left.flush();
            if (right != null) right.flush();
        }
    }

    private DiffResult analyzeImages(BufferedImage left, BufferedImage right, boolean render) throws IOException {

        if (left == null || right == null) {
            throw new IOException("Could not decode one of the images");
        }

        long leftHash = PerceptualHash.compute(left);
        long rightHash = PerceptualHash.compute(right);
        int hashDistance = PerceptualHash.hammingDistance(leftHash, rightHash);
        double hashSimilarity = PerceptualHash.similarityPercent(hashDistance);
        double ssim = SsimCalculator.compute(left, right);

        boolean dimensionsMatch = left.getWidth() == right.getWidth() && left.getHeight() == right.getHeight();

        if (!dimensionsMatch) {
            return new DiffResult(false, null, hashDistance, hashSimilarity, ssim, null,
                    "Dimensions differ (%dx%d vs %dx%d): pixel diff skipped, SSIM computed on a resized copy"
                            .formatted(left.getWidth(), left.getHeight(), right.getWidth(), right.getHeight()));
        }

        int width = left.getWidth();
        int height = left.getHeight();
        BufferedImage diffImage = render ? new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB) : null;
        long changedPixels = 0;

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int a = left.getRGB(x, y);
                int b = right.getRGB(x, y);

                int dr = Math.abs(((a >> 16) & 0xFF) - ((b >> 16) & 0xFF));
                int dg = Math.abs(((a >> 8) & 0xFF) - ((b >> 8) & 0xFF));
                int db = Math.abs((a & 0xFF) - (b & 0xFF));

                if (dr + dg + db > CHANGE_THRESHOLD) {
                    changedPixels++;
                    if (render) diffImage.setRGB(x, y, 0xFFFF00FF); // magenta highlight
                } else if (render) {
                    int gray = (((a >> 16) & 0xFF) + ((a >> 8) & 0xFF) + (a & 0xFF)) / 3;
                    int dimmed = gray / 3;
                    diffImage.setRGB(x, y, 0xFF000000 | (dimmed << 16) | (dimmed << 8) | dimmed);
                }
            }
        }

        double pixelDiffPercent = (changedPixels * 100.0) / ((double) width * height);
        return new DiffResult(true, pixelDiffPercent, hashDistance, hashSimilarity, ssim, diffImage, null);
    }
}
