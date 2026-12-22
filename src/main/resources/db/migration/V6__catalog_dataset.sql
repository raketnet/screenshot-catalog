-- One local dataset per catalog database. Legacy catalogs adopt their root
-- on the first successful binding after all existing paths are checked.
CREATE TABLE catalog_dataset (
    id INT PRIMARY KEY CHECK (id = 1),
    root_path VARCHAR(4096) NOT NULL
);
