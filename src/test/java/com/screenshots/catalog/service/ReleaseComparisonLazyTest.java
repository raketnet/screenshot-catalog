package com.screenshots.catalog.service;

import com.screenshots.catalog.db.DatabaseConfig;
import com.screenshots.catalog.model.ChangeStatus;
import com.screenshots.catalog.repository.ScreenshotRepository;
import org.junit.jupiter.api.Test;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ReleaseComparisonLazyTest {
    @Test
    void onlyComputesMetricsForChangedItemsOnRequestedPage() {
        var db = new DatabaseConfig("jdbc:h2:mem:lazy-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        var repository = new ScreenshotRepository(db.dataSource());
        var calls = new AtomicInteger();
        var diff = new ImageDiffService() {
            @Override
            public DiffResult metrics(com.screenshots.catalog.model.Screenshot left, com.screenshots.catalog.model.Screenshot right) {
                calls.incrementAndGet();
                return new DiffResult(true, 12.0, 0, 100.0, 0.9, null, null);
            }
        };
        for (String release : new String[]{"1", "2"}) {
            long window = repository.getOrCreateWindow(repository.getOrCreateComponent(
                    repository.getOrCreateRelease(release), "Auth"), "Login");
            for (int i = 0; i < 10; i++) {
                repository.upsert(new ScreenshotRepository.NewScreenshot(window, "screen" + i + ".png",
                        release + "/screen" + i + ".png", null, 32, 32, 100,
                        release.repeat(64), 0, LocalDateTime.now()));
            }
        }
        var service = new ReleaseComparisonService(repository, diff);
        var page = service.compareReleases("1", "2", 3, 4);
        assertEquals(10, page.changedCount());
        assertEquals(10, page.changesTotal());
        assertEquals(3, page.changes().size());
        assertEquals(3, calls.get());
        assertEquals(12.0, page.changes().getFirst().pixelDifferencePercentage());
        var empty = service.compareReleases("1", "2", ChangeStatus.APPROVED, 3, 0);
        assertEquals(0, empty.changesTotal());
        assertEquals(3, calls.get());
    }
}
