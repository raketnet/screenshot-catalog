package com.screenshots.catalog.api;

import com.screenshots.catalog.dto.ErrorResponse;
import com.screenshots.catalog.repository.ScreenshotRepository;
import com.screenshots.catalog.service.ScreenshotQueryService;
import io.javalin.Javalin;

import java.util.Optional;

import static com.screenshots.catalog.api.RouteSupport.*;

public final class CatalogController {
    private CatalogController() {}

    public static void register(Javalin app, ScreenshotQueryService queryService) {
        app.get("/api/releases", ctx -> ctx.json(queryService.releases()));

        app.get("/api/releases/{release}/components", ctx ->
                ctx.json(queryService.components(ctx.pathParam("release"))));

        app.get("/api/releases/{release}/components/{component}/windows", ctx ->
                ctx.json(queryService.windows(ctx.pathParam("release"), ctx.pathParam("component"))));

        // Paginated: default 100 per page, capped at 500. Response is {items, total, limit, offset}.
        app.get("/api/search", ctx -> {
            var filters = new ScreenshotRepository.SearchFilters(
                    ctx.queryParam("release"),
                    ctx.queryParam("component"),
                    ctx.queryParam("window"),
                    ctx.queryParam("fileName"),
                    parseDateTime(ctx.queryParam("dateFrom")),
                    parseDateTime(ctx.queryParam("dateTo")),
                    parseInt(ctx.queryParam("minWidth")),
                    parseInt(ctx.queryParam("maxWidth")),
                    parseInt(ctx.queryParam("minHeight")),
                    parseInt(ctx.queryParam("maxHeight")),
                    parseLong(ctx.queryParam("minSizeBytes")),
                    parseLong(ctx.queryParam("maxSizeBytes")),
                    ctx.queryParam("sha256"),
                    ctx.queryParam("q"),
                    ctx.queryParam("swingClass"),
                    ctx.queryParam("theme"),
                    ctx.queryParam("plafVersion"),
                    ctx.queryParam("locale"),
                    ctx.queryParam("windowClass")
            );
            int limit = clamp(Optional.ofNullable(parseInt(ctx.queryParam("limit"))).orElse(100), 1, 500);
            int offset = Math.max(Optional.ofNullable(parseInt(ctx.queryParam("offset"))).orElse(0), 0);
            boolean exact = "true".equalsIgnoreCase(ctx.queryParam("exact")) || "1".equals(ctx.queryParam("exact"));
            ctx.json(queryService.searchPaged(filters, exact, limit, offset));
        });

        // Every distinct Swing class seen across the catalog - for populating a search dropdown.
        app.get("/api/swing-classes", ctx -> ctx.json(queryService.swingClasses()));

        // Perceptual-hash similarity search: GET /api/similar/{id}?maxDistance=8
        app.get("/api/similar/{id}", ctx -> {
            long id = Long.parseLong(ctx.pathParam("id"));
            int maxDistance = Optional.ofNullable(parseInt(ctx.queryParam("maxDistance"))).orElse(8);
            try {
                ctx.json(queryService.similarTo(id, maxDistance));
            } catch (java.util.NoSuchElementException e) {
                ctx.status(404).json(new ErrorResponse(e.getMessage()));
            }
        });

        // Exact-duplicate groups (same SHA-256) within one release.
        app.get("/api/duplicates", ctx -> {
            String release = ctx.queryParam("release");
            if (release == null) {
                ctx.status(400).json(new ErrorResponse("release query param is required"));
                return;
            }
            ctx.json(queryService.exactDuplicates(release));
        });

        // Full detail view: screenshot facts + optional Swing metadata + component list.
        app.get("/api/screenshots/{id}", ctx -> {
            long id = Long.parseLong(ctx.pathParam("id"));
            var detail = queryService.detail(id);
            if (detail.isEmpty()) {
                ctx.status(404).json(new ErrorResponse("No screenshot with id " + id));
                return;
            }
            ctx.json(detail.get());
        });
    }
}
