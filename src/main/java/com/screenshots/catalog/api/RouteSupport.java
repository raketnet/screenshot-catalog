package com.screenshots.catalog.api;

import com.screenshots.catalog.dto.ErrorResponse;
import com.screenshots.catalog.model.ChangeStatus;

import java.time.LocalDateTime;

final class RouteSupport {
    private RouteSupport() {}
    private static final java.util.concurrent.Semaphore IMAGE_WORK = new java.util.concurrent.Semaphore(2, true);

    static void imageWork(io.javalin.http.Context ctx, io.javalin.http.Handler handler) throws Exception {
        if (!IMAGE_WORK.tryAcquire()) {
            ctx.header("Retry-After", "1");
            ctx.status(503).json(new ErrorResponse("Image processing is busy - retry shortly"));
            return;
        }
        try {
            handler.handle(ctx);
        } finally {
            IMAGE_WORK.release();
        }
    }

    static Long parseLong(String value) {
        if (value == null || value.isBlank()) return null;
        try { return Long.parseLong(value); } catch (NumberFormatException e) { return null; }
    }

    static Integer parseInt(String value) {
        if (value == null || value.isBlank()) return null;
        try { return Integer.parseInt(value); } catch (NumberFormatException e) { return null; }
    }

    static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    static ChangeStatus parseChangeStatus(String value) {
        if (value == null || value.isBlank()) return null;
        try { return ChangeStatus.valueOf(value.trim().toUpperCase(java.util.Locale.ROOT)); } catch (IllegalArgumentException e) { return null; }
    }

    static LocalDateTime parseDateTime(String value) {
        if (value == null || value.isBlank()) return null;
        try { return LocalDateTime.parse(value); } catch (Exception e) { return null; }
    }
}
