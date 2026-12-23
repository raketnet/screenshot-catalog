package com.screenshots.catalog.api;

import com.screenshots.catalog.dto.ErrorResponse;
import com.screenshots.catalog.dto.ScanRequest;
import com.screenshots.catalog.dto.ScanStartedResponse;
import com.screenshots.catalog.security.ScanPathValidator;
import com.screenshots.catalog.service.ScreenshotScanCoordinator;
import io.javalin.Javalin;

import java.nio.file.Path;

import static com.screenshots.catalog.api.RouteSupport.*;

public final class ScanController {
    private ScanController() {}

    public static void register(Javalin app, ScreenshotScanCoordinator scanCoordinator, ScanPathValidator scanPathValidator) {
        // POST /api/scan - starts a scan asynchronously by default: returns 202 immediately, the
        // actual scan runs on a dedicated background thread (ScreenshotScanCoordinator), and the
        // caller polls GET /api/scan/status for progress. Add ?sync=true to get the old blocking
        // behavior back (this HTTP call waits for the whole scan and returns the full ScanResult) -
        // useful for scripts/CI that want to wait, but it still goes through the same coordinator
        // and its single-scan guard, so it can never race with an async-triggered scan.
        app.post("/api/scan", ctx -> {
            ScanRequest req = ctx.bodyAsClass(ScanRequest.class);
            if (req.rootPath() == null || req.rootPath().isBlank()) {
                ctx.status(400).json(new ErrorResponse("rootPath is required (the Repository/ folder containing Release_x.y subfolders)"));
                return;
            }

            Path requested = Path.of(req.rootPath()).toAbsolutePath().normalize();
            var validation = scanPathValidator.validate(requested);
            if (!validation.allowed()) {
                System.out.println("REJECTED scan request for " + requested + ": " + validation.reason());
                ctx.status(403).json(new ErrorResponse(validation.reason()));
                return;
            }

            // Scan the canonicalized real path, not whatever form the caller happened to type -
            // otherwise file identity shifts between scans if the same root is ever typed slightly
            // differently (case, trailing slash, a mount alias), and the rescan cleanup deletes and
            // recreates every single row, every time. See ScanPathValidator's class doc.
            boolean full = "true".equalsIgnoreCase(ctx.queryParam("full"));
            var startResult = scanCoordinator.tryStartScan(validation.canonicalPath(), full);
            if (!startResult.started()) {
                ctx.status(409).json(new ErrorResponse(startResult.reason()));
                return;
            }

            boolean sync = "true".equalsIgnoreCase(ctx.queryParam("sync")) || "1".equals(ctx.queryParam("sync"));
            if (!sync) {
                ctx.header("X-Scan-Id", startResult.scanId());
                ctx.status(202).json(new ScanStartedResponse(true,
                        "Scan started - poll GET /api/scan/status for progress."));
                return;
            }

            ScreenshotScanCoordinator.ProgressSnapshot finished;
            try {
                finished = startResult.completion().get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ctx.status(503).json(new ErrorResponse("Interrupted while waiting for scan"));
                return;
            }
            if (finished.status() == ScreenshotScanCoordinator.Status.FAILED) {
                ctx.status(400).json(new ErrorResponse(finished.errorMessage()));
            } else {
                ctx.json(finished.result());
            }
        });

        // GET /api/scan/status - poll this while a scan (started without ?sync=true) is running.
        app.get("/api/scan/status", ctx -> ctx.json(scanCoordinator.currentStatus()));

    }
}
