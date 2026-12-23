package com.screenshots.catalog.service;

import java.awt.Image;
import java.awt.image.BufferedImage;

/**
 * Structural Similarity Index (SSIM), computed as the average SSIM over
 * non-overlapping 8x8 blocks rather than a full sliding Gaussian window -
 * a standard simplification that's much cheaper and close enough for
 * screenshot-to-screenshot regression comparison.
 *
 * Score is in [-1, 1]; 1.0 means structurally identical. In practice for
 * screenshots this stays in [0, 1], with values above ~0.95 indicating
 * "looks the same" and anything meaningfully lower flagging a real
 * structural/layout change.
 */
public final class SsimCalculator {

    private static final double K1 = 0.01;
    private static final double K2 = 0.03;
    private static final double L = 255; // dynamic range of 8-bit grayscale
    private static final double C1 = (K1 * L) * (K1 * L);
    private static final double C2 = (K2 * L) * (K2 * L);
    private static final int BLOCK = 8;

    private SsimCalculator() {
    }

    /**
     * Computes SSIM between two images. If dimensions differ, {@code right} is
     * resized to match {@code left} first - this makes the score approximate
     * but still meaningful as a "how similar do these look" signal.
     */
    public static double compute(BufferedImage left, BufferedImage right) {
        BufferedImage b = (left.getWidth() == right.getWidth() && left.getHeight() == right.getHeight())
                ? right
                : resize(right, left.getWidth(), left.getHeight());

        try {

        int width = left.getWidth();
        int height = left.getHeight();

        double total = 0;
        int blocks = 0;

        for (int by = 0; by + BLOCK <= height; by += BLOCK) {
            for (int bx = 0; bx + BLOCK <= width; bx += BLOCK) {
                total += blockSsim(left, b, bx, by);
                blocks++;
            }
        }

        return blocks == 0 ? 1.0 : total / blocks;
        } finally {
            if (b != right) b.flush();
        }
    }

    private static double blockSsim(BufferedImage a, BufferedImage b, int bx, int by) {
        int n = BLOCK * BLOCK;
        double meanA = 0, meanB = 0;
        for (int y = by; y < by + BLOCK; y++) {
            for (int x = bx; x < bx + BLOCK; x++) {
                meanA += gray(a.getRGB(x, y));
                meanB += gray(b.getRGB(x, y));
            }
        }
        meanA /= n;
        meanB /= n;

        double varA = 0, varB = 0, covAB = 0;
        for (int y = by; y < by + BLOCK; y++) {
            for (int x = bx; x < bx + BLOCK; x++) {
                double da = gray(a.getRGB(x, y)) - meanA;
                double db = gray(b.getRGB(x, y)) - meanB;
                varA += da * da;
                varB += db * db;
                covAB += da * db;
            }
        }
        varA /= (n - 1);
        varB /= (n - 1);
        covAB /= (n - 1);

        double numerator = (2 * meanA * meanB + C1) * (2 * covAB + C2);
        double denominator = (meanA * meanA + meanB * meanB + C1) * (varA + varB + C2);
        return numerator / denominator;
    }

    private static BufferedImage resize(BufferedImage src, int w, int h) {
        Image scaled = src.getScaledInstance(w, h, Image.SCALE_SMOOTH);
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var graphics = out.createGraphics();
        try { graphics.drawImage(scaled, 0, 0, null); }
        finally { graphics.dispose(); scaled.flush(); }
        return out;
    }

    private static double gray(int rgb) {
        return 0.299 * ((rgb >>> 16) & 255) + 0.587 * ((rgb >>> 8) & 255) + 0.114 * (rgb & 255);
    }
}
