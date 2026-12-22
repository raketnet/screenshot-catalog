package com.screenshots.catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.screenshots.catalog.config.AppConfig;
import com.screenshots.catalog.db.DatabaseConfig;
import com.screenshots.catalog.dto.ErrorResponse;
import com.screenshots.catalog.model.Screenshot;
import com.screenshots.catalog.repository.ScreenshotRepository;
import com.screenshots.catalog.security.RateLimiter;
import com.screenshots.catalog.security.ScanPathValidator;
import com.screenshots.catalog.service.ImageDiffService;
import com.screenshots.catalog.service.ScreenshotQueryService;
import com.screenshots.catalog.service.ScreenshotScanCoordinator;
import com.screenshots.catalog.service.ScreenshotScanService;
import com.screenshots.catalog.service.ThumbnailService;
import io.javalin.Javalin;
import io.javalin.json.JavalinJackson;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public class App {

    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static void main(String[] args) {
        AppConfig config = AppConfig.fromEnv();

        DatabaseConfig db = new DatabaseConfig(config.jdbcUrl(), config.dbUser(), config.dbPassword());
        ScreenshotRepository repository = new ScreenshotRepository(db.dataSource());
        var fileAccess = new com.screenshots.catalog.security.ScreenshotFileAccess(config.allowedScanRoots());
        ImageDiffService imageDiffService = new ImageDiffService(fileAccess);
        ThumbnailService thumbnailService = new ThumbnailService(fileAccess);
        ScreenshotScanService scanService = new ScreenshotScanService(repository, fileAccess);
        ScreenshotScanCoordinator scanCoordinator = new ScreenshotScanCoordinator(scanService);
        ScreenshotQueryService queryService = new ScreenshotQueryService(repository, imageDiffService);
        ScanPathValidator scanPathValidator = new ScanPathValidator(config.allowedScanRoots());
        RateLimiter rateLimiter = new RateLimiter(config.rateLimitPerMinute());

        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

        Javalin app = Javalin.create(cfg -> {
            cfg.jsonMapper(new JavalinJackson(mapper, true));
            // Everything static (built React UI, openapi.yaml, swagger-ui.html) lives together
            // under resources/public and is served at "/" via a single mapping - deliberately
            // just one staticFiles registration, not two, to avoid any ambiguity between static
            // resource resolution and the /api/* routes below.
            cfg.staticFiles.add(staticFiles -> {
                staticFiles.hostedPath = "/";
                staticFiles.directory = "/public";
                staticFiles.location = io.javalin.http.staticfiles.Location.CLASSPATH;
            });

            // CORS: same-origin requests (the normal "java -jar, open localhost:PORT" workflow)
            // are never subject to CORS at all, so this only matters for cross-origin callers -
            // e.g. running `npm run dev` against a real backend, or a separately hosted UI.
            // Explicit allowlist, not anyHost(), plus whatever SCREENSHOT_ALLOWED_ORIGINS adds.
            List<String> allowedOrigins = new ArrayList<>(List.of(
                    "http://localhost:" + config.port(),
                    "http://127.0.0.1:" + config.port(),
                    "http://localhost:5173",   // Vite dev server default
                    "http://127.0.0.1:5173"
            ));
            allowedOrigins.addAll(config.extraAllowedOrigins());
            String[] originsArray = allowedOrigins.toArray(new String[0]);
            String firstOrigin = originsArray[0];
            String[] remainingOrigins = java.util.Arrays.copyOfRange(originsArray, 1, originsArray.length);
            cfg.bundledPlugins.enableCors(cors -> cors.addRule(rule -> rule.allowHost(firstOrigin, remainingOrigins)));
        });

        // Audit log: every request, plus the requested path specifically for scans.
        app.before(ctx -> {
            String line = "%s  %-6s %s  from %s".formatted(
                    LocalDateTime.now().format(LOG_TIME), ctx.method(), ctx.path(), ctx.ip());
            System.out.println(line);
        });

        // Optional API key auth (SCREENSHOT_API_KEY). Off by default - if unset, every request
        // is allowed through, so local testing needs no extra setup. Only applies to /api/*;
        // the UI and static assets always load so the app is at least visible without a key.
        // Accepts the key via the X-API-Key header (normal API calls) OR a ?key= query param
        // (needed for plain <img src> / <a href> tags in the release report and the UI's image
        // loading, which can't attach headers).
        if (config.apiKey().isPresent()) {
            String requiredKey = config.apiKey().get();
            app.before("/api/*", ctx -> {
                String provided = ctx.header("X-API-Key");
                if (provided == null) provided = ctx.queryParam("key");
                if (provided == null || !constantTimeEquals(provided, requiredKey)) {
                    throw new io.javalin.http.UnauthorizedResponse("Missing or invalid API key");
                }
            });
            System.out.println("API key auth ENABLED - all /api/* requests require X-API-Key header or key= query param.");
        } else {
            System.out.println("API key auth disabled (SCREENSHOT_API_KEY not set) - fine for local testing, " +
                    "not recommended if this is reachable beyond your own machine.");
        }

        // Rate limiting on the expensive endpoints - real pixel-by-pixel work, not just a lookup.
        app.before("/api/diff", ctx -> enforceRateLimit(ctx, rateLimiter));
        app.before("/api/diff/image", ctx -> enforceRateLimit(ctx, rateLimiter));
        app.before("/api/scan", ctx -> enforceRateLimit(ctx, rateLimiter));
        app.before("/api/compare/releases", ctx -> enforceRateLimit(ctx, rateLimiter));
        app.before("/api/reports/release", ctx -> enforceRateLimit(ctx, rateLimiter));

        // Safety net for anything that escapes the explicit try/catch blocks below - log full
        // details server-side, but don't hand a stack trace to the client.
        app.exception(io.javalin.http.HttpResponseException.class, (e, ctx) ->
                ctx.status(e.getStatus()).json(new ErrorResponse(e.getMessage())));
        app.exception(Exception.class, (e, ctx) -> {
            System.err.println("Unhandled exception on " + ctx.method() + " " + ctx.path() + ": " + e);
            e.printStackTrace();
            ctx.status(500).json(new ErrorResponse("Internal error - see server logs"));
        });

        com.screenshots.catalog.api.ScanController.register(app, scanCoordinator, scanPathValidator);
        com.screenshots.catalog.api.CatalogController.register(app, queryService);
        com.screenshots.catalog.api.ReviewController.register(app, queryService);
        com.screenshots.catalog.api.ImageController.register(app, queryService, repository, thumbnailService, fileAccess);

        app.events(events -> events.serverStopping(scanCoordinator::close));
        try {
            app.start(config.bindHost(), config.port());
        } catch (RuntimeException | Error failure) {
            scanCoordinator.close();
            throw failure;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(app::stop, "catalog-shutdown"));
        System.out.println("Screenshot Catalog running on http://localhost:" + config.port());
        System.out.println("Contact Sheet UI:       http://localhost:" + config.port() + "/");
        System.out.println("Swagger UI:             http://localhost:" + config.port() + "/swagger-ui.html");
        System.out.println("Allowed scan roots:     " + config.allowedScanRoots());
    }

    private static void enforceRateLimit(io.javalin.http.Context ctx, RateLimiter rateLimiter) {
        if (!rateLimiter.allow(ctx.ip())) {
            throw new io.javalin.http.HttpResponseException(429, "Rate limit exceeded - try again shortly");
        }
    }

    /** Avoids leaking key length/content via response-timing differences on comparison. */
    private static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) return false;
        int result = 0;
        for (int i = 0; i < a.length(); i++) result |= a.charAt(i) ^ b.charAt(i);
        return result == 0;
    }

}
