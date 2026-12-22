package com.screenshots.catalog.api;

import com.screenshots.catalog.dto.ErrorResponse;
import com.screenshots.catalog.model.Screenshot;
import com.screenshots.catalog.repository.ScreenshotRepository;
import com.screenshots.catalog.service.ImageDiffService;
import com.screenshots.catalog.service.ScreenshotQueryService;
import com.screenshots.catalog.service.ThumbnailService;
import io.javalin.Javalin;
import io.javalin.http.ContentType;

import javax.imageio.ImageIO;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static com.screenshots.catalog.api.RouteSupport.*;

public final class ImageController {
    private ImageController() {}

    public static void register(Javalin app, ScreenshotQueryService queryService, ScreenshotRepository repository, ThumbnailService thumbnailService, com.screenshots.catalog.security.ScreenshotFileAccess fileAccess) {
        app.get("/api/diff", ctx -> imageWork(ctx, work -> {
            Long leftId = parseLong(work.queryParam("leftId"));
            Long rightId = parseLong(work.queryParam("rightId"));
            if (leftId == null || rightId == null) {
                work.status(400).json(new ErrorResponse("leftId and rightId query params are required"));
                return;
            }
            Optional<Screenshot> left = repository.findById(leftId);
            Optional<Screenshot> right = repository.findById(rightId);
            if (left.isEmpty() || right.isEmpty()) {
                work.status(404).json(new ErrorResponse("leftId and/or rightId do not exist in the catalog"));
                return;
            }
            try {
                work.json(queryService.diff(left.get(), right.get()));
            } catch (IOException e) {
                work.status(400).json(new ErrorResponse("Could not compute diff: " + e.getMessage()));
            }
        }));

        app.get("/api/diff/image", ctx -> imageWork(ctx, work -> {
            Long leftId = parseLong(work.queryParam("leftId"));
            Long rightId = parseLong(work.queryParam("rightId"));
            if (leftId == null || rightId == null) {
                work.status(400).json(new ErrorResponse("leftId and rightId query params are required"));
                return;
            }
            Optional<Screenshot> left = repository.findById(leftId);
            Optional<Screenshot> right = repository.findById(rightId);
            if (left.isEmpty() || right.isEmpty()) {
                work.status(404).json(new ErrorResponse("leftId and/or rightId do not exist in the catalog"));
                return;
            }
            try {
                ImageDiffService imageDiffService = new ImageDiffService(fileAccess);
                var result = imageDiffService.diff(Path.of(left.get().filePath()), Path.of(right.get().filePath()));
                if (result.diffImage() == null) {
                    work.status(422).json(new ErrorResponse(result.note()));
                    return;
                }
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                ImageIO.write(result.diffImage(), "png", buffer);
                work.contentType("image/png");
                work.result(buffer.toByteArray());
            } catch (IOException e) {
                work.status(400).json(new ErrorResponse("Could not compute diff: " + e.getMessage()));
            }
        }));

        app.get("/api/images/{id}", ctx -> {
            long id = Long.parseLong(ctx.pathParam("id"));
            Optional<Screenshot> shot = repository.findById(id);
            if (shot.isEmpty()) {
                ctx.status(404).json(new ErrorResponse("No screenshot with id " + id));
                return;
            }
            Path file = Path.of(shot.get().filePath());
            if (!Files.exists(file)) {
                ctx.status(404).json(new ErrorResponse("File no longer exists on disk: " + file));
                return;
            }
            String contentType = Files.probeContentType(file);
            ctx.contentType(contentType != null ? contentType : ContentType.APPLICATION_OCTET_STREAM.getMimeType());
            ctx.header("Cache-Control", "private, no-store");
            try {
                ctx.result(fileAccess.openImage(file));
            } catch (IOException e) {
                ctx.status(404).json(new ErrorResponse("Image unavailable"));
            }
        });

        // Downscaled preview for grid/timeline browsing - GET /api/images/{id}/thumbnail?maxDimension=480.
        // Cached in memory keyed by content hash, so it never goes stale across rescans (see ThumbnailService).
        app.get("/api/images/{id}/thumbnail", ctx -> imageWork(ctx, work -> {
            long id = Long.parseLong(work.pathParam("id"));
            Optional<Screenshot> shot = repository.findById(id);
            if (shot.isEmpty()) {
                work.status(404).json(new ErrorResponse("No screenshot with id " + id));
                return;
            }
            Path file = Path.of(shot.get().filePath());
            if (!Files.exists(file)) {
                work.status(404).json(new ErrorResponse("File no longer exists on disk: " + file));
                return;
            }
            int maxDimension = ThumbnailService.clampDimension(parseInt(work.queryParam("maxDimension")));
            try {
                byte[] thumbnail = thumbnailService.getThumbnail(file, shot.get().sha256(), maxDimension);
                work.contentType("image/png");
                work.header("Cache-Control", "private, no-store");
                work.result(thumbnail);
            } catch (IOException e) {
                work.status(400).json(new ErrorResponse("Could not generate thumbnail: " + e.getMessage()));
            }
        }));

    }
}
