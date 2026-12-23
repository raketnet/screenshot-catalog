# Query performance

Exact duplicate detection uses a single statement rather than one query per duplicate hash. Similarity search filters each JDBC row before constructing a Screenshot object; it still performs a full scan and H2 may buffer the result internally.

V7 adds composite indexes for window/file lookups and component membership. These are candidates based on query shape, not measured improvements. The case-insensitive LOWER(swing_class) predicate may only benefit from the leading screenshot_id column.

## Verification

Run H2 EXPLAIN ANALYZE against a representative populated catalog for exact search, duplicate grouping and component filters. Compare execution time and scanned rows before and after V7. Measure scan write overhead as well. Leading-wildcard LIKE and arbitrary Hamming distance are not ordinary B-tree lookups.

No migration or performance benchmark has been verified yet.
