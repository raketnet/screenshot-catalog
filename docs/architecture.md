# Screenshot Catalog Architecture

## Design goals

Local-first, offline operation with a single Java 25 process, embedded H2 database and a bundled React UI. The screenshot directory is the source of truth; the database is a searchable index with review decisions. No external service, Docker or Node.js runtime is required for the packaged application.

## Components

```mermaid
flowchart TD
    UI[Bundled React UI] --> API[Javalin HTTP API]
    API --> Scan[ScanController]
    API --> Catalog[CatalogController]
    API --> Review[ReviewController]
    API --> Images[ImageController]
    Scan --> Coord[ScreenshotScanCoordinator]
    Coord --> Import[ScreenshotScanService]
    Catalog --> Query[ScreenshotQueryService]
    Review --> Query
    Images --> Query
    Images --> Thumb[ThumbnailService]
    Query --> Compare[ReleaseComparisonService]
    Query --> Diff[ImageDiffService]
    Compare --> Diff
    Import --> Access[ScreenshotFileAccess]
    Diff --> Access
    Thumb --> Access
    Images --> Access
    Access --> FS[Local screenshot files]
    Import --> Repo[ScreenshotRepository]
    Query --> Repo
    Compare --> Repo
    Repo --> DB[(Embedded H2)]
```

App.java is the composition root. Controllers translate HTTP requests and responses. Services implement use cases. ScreenshotRepository exposes the persistence API and delegates specialized SQL to DatasetRepository, SearchRepository, MetadataRepository and ReviewRepository. These delegates are implementation details, not separate deployable modules.

## Scan lifecycle

```mermaid
sequenceDiagram
    participant UI
    participant API as ScanController
    participant Worker as ScanCoordinator
    participant Scan as ScreenshotScanService
    participant DB as H2
    UI->>API: POST /api/scan
    API->>Worker: Start validated root
    API-->>UI: 202 + X-Scan-Id
    Worker->>Scan: Traverse dataset
    Scan->>DB: Bind dataset root
    loop Each screenshot
        Scan->>DB: Begin transaction
        Scan->>DB: Upsert image and metadata
        alt Import succeeds
            Scan->>DB: Commit
        else Import fails
            Scan->>DB: Rollback
        end
    end
    Scan->>DB: Prune confirmed missing entries
    UI->>API: GET /api/scan/status
    API-->>UI: Latest progress and scan ID
```

A scan reuses one JDBC connection. Each file and the final cleanup batch have their own transaction; the entire scan is not an atomic snapshot. Previously committed files remain visible. Missing-file cleanup runs after traversal and never removes original screenshot files. A database is bound to one canonical repository root. Review decisions are associated with indexed content hashes.

## Local deployment and constraints

Build with Java 25 and Maven using `mvn clean package`, then run `java -jar target/screenshot-catalog.jar`. The built UI is committed under resources/public so Node.js is only needed when rebuilding frontend sources. The listener defaults to loopback; a non-loopback bind requires an API key. Configure screenshot roots explicitly for mounted datasets outside the default permitted directories.

Image operations are bounded by file and pixel limits and HTTP concurrency protection. Filesystem validation reduces but cannot eliminate concurrent replacement risks; use trusted dataset directories. Rescan changed files before reviewing. Optional Swagger assets may require network access. The existing remote authentication flow still supports query-string keys and should not be used over untrusted networks without further hardening.

## Verification

Run `mvn clean verify` and test the packaged JAR locally. Architecture diagrams describe intended implementation; runtime behavior and migration compatibility require verification.
