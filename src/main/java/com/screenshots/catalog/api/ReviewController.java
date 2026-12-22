package com.screenshots.catalog.api;

import com.screenshots.catalog.dto.AcknowledgeRequest;
import com.screenshots.catalog.dto.ErrorResponse;
import com.screenshots.catalog.model.ChangeStatus;
import com.screenshots.catalog.service.ReleaseReportRenderer;
import com.screenshots.catalog.service.ScreenshotQueryService;
import io.javalin.Javalin;

import java.util.Optional;

import static com.screenshots.catalog.api.RouteSupport.*;

public final class ReviewController {
    private ReviewController() {}

    public static void register(Javalin app, ScreenshotQueryService queryService) {
        // GET /api/compare/releases?from=24.1&to=24.2[&limit=&offset=&status=pending] - the data behind
        // the automatic release report. `changes` is paginated (default 200/page, capped 1000). If `status`
        // is given (pending/approved/rejected), both the list and the summary counts are narrowed to just
        // that status - "?status=pending" gives an accurate "what's left to review" picture.
        app.get("/api/compare/releases", ctx -> imageWork(ctx, work -> {
            String from = work.queryParam("from");
            String to = work.queryParam("to");
            if (from == null || to == null) {
                work.status(400).json(new ErrorResponse("from and to query params are required"));
                return;
            }
            int limit = clamp(Optional.ofNullable(parseInt(work.queryParam("limit"))).orElse(200), 1, 1000);
            int offset = Math.max(Optional.ofNullable(parseInt(work.queryParam("offset"))).orElse(0), 0);
            ChangeStatus statusFilter = parseChangeStatus(work.queryParam("status"));
            if (work.queryParam("status") != null && statusFilter == null) {
                work.status(400).json(new ErrorResponse("status must be one of PENDING, APPROVED, REJECTED"));
                return;
            }
            work.json(queryService.compareReleases(from, to, statusFilter, limit, offset));
        }));

        // POST /api/changes/status {leftId, rightId, status, note?, acknowledgedBy?} - record a human
        // review decision on a screenshot pair (approve as intentional, or reject as a real regression).
        // Exactly one of leftId/rightId may be omitted, for a NEW or REMOVED screenshot with nothing to
        // pair it against. The same pair is recognized whether it came from a release comparison
        // (ScreenshotChange.fromId/toId) or an ad-hoc /api/diff call (DiffSummary.leftId/rightId) - both
        // read and write through this same table.
        app.post("/api/changes/status", ctx -> {
            var req = ctx.bodyAsClass(AcknowledgeRequest.class);
            if (req.leftId() == null && req.rightId() == null) {
                ctx.status(400).json(new ErrorResponse("leftId and rightId cannot both be null"));
                return;
            }
            ChangeStatus status = parseChangeStatus(req.status());
            if (status == null) {
                ctx.status(400).json(new ErrorResponse("status must be one of PENDING, APPROVED, REJECTED"));
                return;
            }
            try {
                var ack = queryService.acknowledge(req.leftId(), req.rightId(), status, req.note(), req.acknowledgedBy());
                ctx.json(ack);
            } catch (IllegalArgumentException e) {
                ctx.status(400).json(new ErrorResponse(e.getMessage()));
            }
        });

        // GET /api/changes/status?leftId=&rightId= - current review status for a pair (defaults to PENDING
        // if never reviewed). Mainly useful for a UI that wants this without pulling a full diff.
        app.get("/api/changes/status", ctx -> {
            Long leftId = parseLong(ctx.queryParam("leftId"));
            Long rightId = parseLong(ctx.queryParam("rightId"));
            if (leftId == null && rightId == null) {
                ctx.status(400).json(new ErrorResponse("leftId and/or rightId query params are required"));
                return;
            }
            ctx.json(queryService.reviewStatus(leftId, rightId));
        });

        // GET /api/reports/release?from=24.1&to=24.2[&download=1] - the same comparison, rendered as a
        // standalone printable/shareable HTML page instead of JSON. Includes a Print/Save-as-PDF button
        // (browser-native print-to-PDF, not server-side PDF generation).
        app.get("/api/reports/release", ctx -> imageWork(ctx, work -> {
            String from = work.queryParam("from");
            String to = work.queryParam("to");
            if (from == null || to == null) {
                work.status(400).json(new ErrorResponse("from and to query params are required"));
                return;
            }
            var report = queryService.buildReleaseReport(from, to);
            // Whatever key authenticated this request (header or query) gets echoed into the
            // report's own image/diff links, so they still work when the report is opened later.
            String effectiveKey = work.header("X-API-Key") != null ? work.header("X-API-Key") : work.queryParam("key");
            String html = ReleaseReportRenderer.render(report, effectiveKey);
            work.contentType("text/html");
            if (work.queryParam("download") != null) {
                work.header("Content-Disposition",
                        "attachment; filename=\"release-report-" + from + "-to-" + to + ".html\"");
            }
            work.result(html);
        }));

    }
}
