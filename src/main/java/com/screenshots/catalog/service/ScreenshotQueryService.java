package com.screenshots.catalog.service;

import com.screenshots.catalog.dto.DiffSummary;
import com.screenshots.catalog.dto.DuplicateGroup;
import com.screenshots.catalog.dto.ReleaseCompareResult;
import com.screenshots.catalog.dto.ReleaseReport;
import com.screenshots.catalog.model.ChangeAcknowledgment;
import com.screenshots.catalog.model.ChangeStatus;
import com.screenshots.catalog.model.Screenshot;
import com.screenshots.catalog.model.ScreenshotDetail;
import com.screenshots.catalog.repository.ScreenshotRepository;
import com.screenshots.catalog.util.VersionComparator;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

public class ScreenshotQueryService {

    private final ScreenshotRepository repository;
    private final ImageDiffService imageDiffService;
    private final ReleaseComparisonService comparisons;

    public ScreenshotQueryService(ScreenshotRepository repository, ImageDiffService imageDiffService) {
        this.repository = repository;
        this.imageDiffService = imageDiffService;
        this.comparisons = new ReleaseComparisonService(repository, imageDiffService);
    }

    public List<String> releases() {
        List<String> names = repository.findAllReleaseNames();
        return names.stream().sorted(VersionComparator.INSTANCE).toList();
    }

    public List<String> components(String release) {
        return repository.findComponentNames(release);
    }

    public List<String> windows(String release, String component) {
        return repository.findWindowNames(release, component);
    }

    public List<Screenshot> search(ScreenshotRepository.SearchFilters filters) {
        return repository.search(filters);
    }

    /** Paginated search - use for the API layer so a huge catalog can't blow up a single response. */
    public ScreenshotRepository.PagedResult<Screenshot> searchPaged(ScreenshotRepository.SearchFilters filters, int limit, int offset) {
        return repository.searchPaged(filters, limit, offset);
    }

    /** See ScreenshotRepository.search(SearchFilters, boolean) for what `exact` does. */
    public ScreenshotRepository.PagedResult<Screenshot> searchPaged(ScreenshotRepository.SearchFilters filters, boolean exact, int limit, int offset) {
        return repository.searchPaged(filters, exact, limit, offset);
    }

    public Optional<Screenshot> byId(long id) {
        return repository.findById(id);
    }

    /** Screenshot plus its optional Swing metadata and component list, for a detail view. */
    public Optional<ScreenshotDetail> detail(long id) {
        return repository.findById(id).map(s -> new ScreenshotDetail(
                s,
                repository.findMetadata(id).orElse(null),
                repository.findComponents(id)
        ));
    }

    /** Every distinct Swing class seen across the catalog - handy for a search UI's autocomplete. */
    public List<String> swingClasses() {
        return repository.findDistinctSwingClasses();
    }

    public DiffSummary diff(Screenshot left, Screenshot right) throws IOException {
        var result = imageDiffService.metrics(left, right);
        ChangeAcknowledgment ack = repository.findAcknowledgment(left.id(), right.id())
                .orElse(ChangeAcknowledgment.pending(left.id(), right.id()));
        return new DiffSummary(
                left.id(), right.id(),
                result.dimensionsMatch(),
                round(result.pixelDifferencePercentage()),
                result.pHashDistance(),
                round(result.pHashSimilarityPercent()),
                round(result.ssimScore()),
                result.note(),
                ack.status(),
                ack.note()
        );
    }

    /* ------------------------------------------------------------------ */
    /* Change review workflow (approve/reject)                              */
    /* ------------------------------------------------------------------ */

    /**
     * Records a human review decision on a screenshot pair. leftId/rightId
     * should match whatever a change's fromId/toId (or a diff's leftId/rightId)
     * were - exactly one may be null, for a NEW or REMOVED screenshot with
     * nothing to pair it against.
     */
    public ChangeAcknowledgment acknowledge(Long leftId, Long rightId, ChangeStatus status, String note, String acknowledgedBy) {
        if (leftId == null && rightId == null) {
            throw new IllegalArgumentException("leftId and rightId cannot both be null");
        }
        return repository.upsertAcknowledgment(leftId, rightId, status, note, acknowledgedBy);
    }

    public ChangeAcknowledgment reviewStatus(Long leftId, Long rightId) {
        return repository.findAcknowledgment(leftId, rightId).orElse(ChangeAcknowledgment.pending(leftId, rightId));
    }

    /** Screenshots whose perceptual hash is within maxDistance of the given screenshot's hash. */
    public List<Screenshot> similarTo(long screenshotId, int maxHammingDistance) {
        Screenshot target = repository.findById(screenshotId)
                .orElseThrow(() -> new NoSuchElementException("No screenshot with id " + screenshotId));
        return repository.findSimilarByPHash(screenshotId, target.pHash(), maxHammingDistance);
    }

    public List<DuplicateGroup> exactDuplicates(String release) {
        return repository.findExactDuplicates(release).stream()
                .map(group -> new DuplicateGroup(group.get(0).sha256(), group.size(), group))
                .toList();
    }

    public ReleaseCompareResult compareReleases(String fromRelease, String toRelease) {
        return comparisons.compareReleases(fromRelease, toRelease);
    }

    public ReleaseCompareResult compareReleases(String fromRelease, String toRelease, int limit, int offset) {
        return comparisons.compareReleases(fromRelease, toRelease, limit, offset);
    }

    public ReleaseCompareResult compareReleases(String fromRelease, String toRelease, ChangeStatus statusFilter, int limit, int offset) {
        return comparisons.compareReleases(fromRelease, toRelease, statusFilter, limit, offset);
    }

    public ReleaseReport buildReleaseReport(String fromRelease, String toRelease) {
        return comparisons.buildReleaseReport(fromRelease, toRelease);
    }

    public ImageDiffService.DiffResult diffImage(Screenshot left, Screenshot right) throws IOException {
        return imageDiffService.diff(Path.of(left.filePath()), Path.of(right.filePath()));
    }

    private static Double round(Double value) {
        return value == null ? null : Math.round(value * 100.0) / 100.0;
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
