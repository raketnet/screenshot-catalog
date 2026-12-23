-- Composite indexes for exact window/file lookup and component membership.
CREATE INDEX idx_screenshots_window_file ON screenshots (window_id, file_name);
CREATE INDEX idx_screenshot_components_membership ON screenshot_components (screenshot_id, swing_class);
