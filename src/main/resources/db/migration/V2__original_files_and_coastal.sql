-- Where each document's original file is kept, and where it came from.
ALTER TABLE source_document
    ADD COLUMN stored_path TEXT,
    ADD COLUMN source_name TEXT NOT NULL DEFAULT 'uploads',
    ADD COLUMN source_url  TEXT;

-- Coastal warnings are a different service from NAVAREA warnings and are kept apart.
ALTER TABLE warning DROP CONSTRAINT warning_warning_type_check;
ALTER TABLE warning ADD CONSTRAINT warning_warning_type_check
    CHECK (warning_type IN ('NAVAREA', 'NOTAM', 'COASTAL'));
