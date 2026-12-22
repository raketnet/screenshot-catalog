package com.screenshots.catalog.service;

import com.screenshots.catalog.dto.ReleaseCompareResult;
import com.screenshots.catalog.dto.ReleaseReport;
import com.screenshots.catalog.dto.ScreenshotChange;
import com.screenshots.catalog.model.ChangeAcknowledgment;
import com.screenshots.catalog.model.ChangeStatus;
import com.screenshots.catalog.model.Screenshot;
import com.screenshots.catalog.repository.ScreenshotRepository;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;

/** Release matching, comparison and report aggregation. */
final class ReleaseComparisonService {
    private final ScreenshotRepository repository;
    private final ImageDiffService imageDiffService;

    ReleaseComparisonService(ScreenshotRepository repository, ImageDiffService imageDiffService) {
        this.repository = repository;
        this.imageDiffService = imageDiffService;
    }

    /**
     * Compares every screenshot in toRelease against fromRelease, matched by
     * (component, window, fileName) - the natural identity for a screenshot
     * that's expected to represent "the same screen" release over release.
     * Unpaginated - returns every change. Used internally (e.g. by the
     * release report, which needs the full picture); the API layer uses the
     * paginated overload below.
     */
    public ReleaseCompareResult compareReleases(String fromRelease, String toRelease) {
        return compareReleases(fromRelease, toRelease, null, Integer.MAX_VALUE, 0);
    }

    /** Same comparison, with the changes list paginated (counts remain totals, not page-scoped). */
    public ReleaseCompareResult compareReleases(String fromRelease, String toRelease, int limit, int offset) {
        return compareReleases(fromRelease, toRelease, null, limit, offset);
    }

    /**
     * Same comparison, optionally filtered down to a single review status first
     * (e.g. "only show me what's still PENDING") - counts and pagination both
     * apply to the filtered set when a status is given, so "?status=pending"
     * gives an accurate "here's what's left to review" picture rather than
     * totals that include already-reviewed changes.
     */
    public ReleaseCompareResult compareReleases(String fromRelease, String toRelease, ChangeStatus statusFilter, int limit, int offset) {
        List<Screenshot> fromShots = repository.findByRelease(fromRelease);
        List<Screenshot> toShots = repository.findByRelease(toRelease);

        Map<MatchKey, Screenshot> fromByKey = new HashMap<>();
        for (Screenshot s : fromShots) fromByKey.put(matchKey(s), s);
        Map<MatchKey, Screenshot> toByKey = new HashMap<>();
        for (Screenshot s : toShots) toByKey.put(matchKey(s), s);

        Set<MatchKey> allKeys = new TreeSet<>(Comparator.comparing(MatchKey::component)
                .thenComparing(MatchKey::window).thenComparing(MatchKey::fileName));
        allKeys.addAll(fromByKey.keySet());
        allKeys.addAll(toByKey.keySet());

        Map<String, ChangeAcknowledgment> acknowledgments = repository.findAllAcknowledgmentsByPairKey();

        List<ScreenshotChange> allChanges = new ArrayList<>();
        int added = 0, removed = 0, changed = 0, unchanged = 0;

        for (MatchKey key : allKeys) {
            Screenshot from = fromByKey.get(key);
            Screenshot to = toByKey.get(key);

            if (from == null) {
                added++;
                allChanges.add(buildChange(to.component(), to.windowName(), to.fileName(),
                        ScreenshotChange.ChangeType.NEW, null, to.id(), null, null, null, acknowledgments));
            } else if (to == null) {
                removed++;
                allChanges.add(buildChange(from.component(), from.windowName(), from.fileName(),
                        ScreenshotChange.ChangeType.REMOVED, from.id(), null, null, null, null, acknowledgments));
            } else if (from.sha256().equals(to.sha256())) {
                unchanged++;
                allChanges.add(buildChange(to.component(), to.windowName(), to.fileName(),
                        ScreenshotChange.ChangeType.UNCHANGED, from.id(), to.id(), 0.0, 1.0, 100.0, acknowledgments));
            } else {
                changed++;
                allChanges.add(buildChange(to.component(), to.windowName(), to.fileName(),
                        ScreenshotChange.ChangeType.CHANGED, from.id(), to.id(), null, null, null, acknowledgments));
            }
        }

        List<ScreenshotChange> filtered = statusFilter == null
                ? allChanges
                : allChanges.stream().filter(ch -> ch.status() == statusFilter).toList();

        // Counts reflect the filtered set when a status filter is active, so "?status=pending"
        // reports how much is actually left to review rather than unfiltered totals.
        int reportedAdded = added, reportedRemoved = removed, reportedChanged = changed, reportedUnchanged = unchanged;
        if (statusFilter != null) {
            reportedAdded = countByType(filtered, ScreenshotChange.ChangeType.NEW);
            reportedRemoved = countByType(filtered, ScreenshotChange.ChangeType.REMOVED);
            reportedChanged = countByType(filtered, ScreenshotChange.ChangeType.CHANGED);
            reportedUnchanged = countByType(filtered, ScreenshotChange.ChangeType.UNCHANGED);
        }

        int changesTotal = filtered.size();
        // Resolve expensive image metrics only for changed screenshots on the requested page.
        List<ScreenshotChange> page = filtered.stream().skip(Math.max(offset, 0)).limit(Math.max(limit, 0))
                .map(change -> enrich(change, fromByKey, toByKey)).toList();

        return new ReleaseCompareResult(fromRelease, toRelease, toShots.size(),
                reportedAdded, reportedRemoved, reportedChanged, reportedUnchanged,
                changesTotal, limit, offset, page);
    }

    private ScreenshotChange enrich(ScreenshotChange change, Map<MatchKey, Screenshot> fromByKey,
                                    Map<MatchKey, Screenshot> toByKey) {
        if (change.changeType() != ScreenshotChange.ChangeType.CHANGED) return change;
        MatchKey key = new MatchKey(change.component(), change.windowName(), change.fileName());
        Screenshot from = fromByKey.get(key);
        Screenshot to = toByKey.get(key);
        try {
            var result = imageDiffService.diff(Path.of(from.filePath()), Path.of(to.filePath()));
            return new ScreenshotChange(change.component(), change.windowName(), change.fileName(),
                    change.changeType(), change.fromId(), change.toId(),
                    round(result.pixelDifferencePercentage()), round(result.ssimScore()),
                    round(result.pHashSimilarityPercent()), change.status(), change.reviewNote());
        } catch (java.io.IOException ignored) {
            // Indexed hashes still prove that the screenshots differ.
            return change;
        }
    }

    private ScreenshotChange buildChange(String component, String windowName, String fileName,
                                          ScreenshotChange.ChangeType type, Long fromId, Long toId,
                                          Double pixelDiff, Double ssim, Double phashSim,
                                          Map<String, ChangeAcknowledgment> acknowledgments) {
        ChangeAcknowledgment ack = acknowledgments.getOrDefault(
                ScreenshotRepository.pairKey(fromId, toId), ChangeAcknowledgment.pending(fromId, toId));
        return new ScreenshotChange(component, windowName, fileName, type, fromId, toId,
                pixelDiff, ssim, phashSim, ack.status(), ack.note());
    }

    private static int countByType(List<ScreenshotChange> changes, ScreenshotChange.ChangeType type) {
        return (int) changes.stream().filter(c -> c.changeType() == type).count();
    }

    /**
     * Everything an "automatic release report" needs: the NEW/REMOVED/CHANGED/
     * UNCHANGED comparison, plus which components and windows are entirely new
     * to this release (not just new screenshots within an existing window),
     * plus a duplicate-screen count for the target release.
     */
    public ReleaseReport buildReleaseReport(String fromRelease, String toRelease) {
        ReleaseCompareResult compare = compareReleases(fromRelease, toRelease);

        List<String> fromComponents = repository.findComponentNames(fromRelease);
        List<String> toComponents = repository.findComponentNames(toRelease);
        List<String> newComponents = toComponents.stream()
                .filter(c -> !fromComponents.contains(c))
                .toList();

        List<String> newWindows = new ArrayList<>();
        for (String component : toComponents) {
            List<String> toWindows = repository.findWindowNames(toRelease, component);
            List<String> fromWindows = fromComponents.contains(component)
                    ? repository.findWindowNames(fromRelease, component)
                    : List.of();
            for (String w : toWindows) {
                if (!fromWindows.contains(w)) newWindows.add(component + " / " + w);
            }
        }

        int duplicateScreenCount = repository.findExactDuplicates(toRelease).stream()
                .mapToInt(List::size)
                .sum();

        return new ReleaseReport(
                fromRelease, toRelease, LocalDateTime.now(),
                compare.totalInToRelease(), compare.newCount(), compare.removedCount(),
                compare.changedCount(), compare.unchangedCount(), duplicateScreenCount,
                newComponents, newWindows, compare.changes()
        );
    }

    private record MatchKey(String component, String window, String fileName) {}

    private static MatchKey matchKey(Screenshot s) {
        return new MatchKey(s.component(), s.windowName(), s.fileName());
    }

    private static Double round(Double value) {
        return value == null ? null : Math.round(value * 100.0) / 100.0;
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
