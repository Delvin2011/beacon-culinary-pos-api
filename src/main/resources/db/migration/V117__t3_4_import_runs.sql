-- T3-4: CSV import in the customer's back office (docs/2026-12-01-csv-import.md).
--
-- import_runs: insert-only record of every apply, saved (APPLIED) or refused for errors (REFUSED): who, which file
-- type, and the counts. Validations are not recorded. Counts only: no row of the file is kept.
-- Audit user columns have no foreign key to users, like V105, V113 and V114: users are hard-deleted.
-- Split across GO batches: CREATE TRIGGER must be the only statement in its batch.

CREATE TABLE [import_runs] (
    [id]              BIGINT IDENTITY(1, 1) NOT NULL CONSTRAINT [PK_import_runs] PRIMARY KEY,
    [data_type]       NVARCHAR(20)  NOT NULL
                          CONSTRAINT [CK_import_runs_data_type]
                          CHECK ([data_type] IN ('locations', 'meal-periods', 'stock-items', 'menu-items', 'recipes', 'staff')),
    [outcome]         NVARCHAR(10)  NOT NULL
                          CONSTRAINT [CK_import_runs_outcome] CHECK ([outcome] IN ('APPLIED', 'REFUSED')),
    [file_rows]       INT           NOT NULL,
    [created_count]   INT           NOT NULL,
    [updated_count]   INT           NOT NULL,
    [unchanged_count] INT           NOT NULL,
    [skipped_count]   INT           NOT NULL,
    [error_count]     INT           NOT NULL,
    [applied_by]      BIGINT        NOT NULL,
    [applied_by_name] NVARCHAR(255) NOT NULL,
    [applied_at]      DATETIME2     NOT NULL,
    CONSTRAINT [CK_import_runs_counts] CHECK ([file_rows] >= 0 AND [created_count] >= 0 AND [updated_count] >= 0
        AND [unchanged_count] >= 0 AND [skipped_count] >= 0 AND [error_count] >= 0),
    CONSTRAINT [CK_import_runs_refused_has_errors] CHECK (([outcome] = 'APPLIED' AND [error_count] = 0)
        OR ([outcome] = 'REFUSED' AND [error_count] > 0))
);
GO

-- Newest first.
CREATE INDEX [IX_import_runs_applied_at] ON [import_runs] ([applied_at] DESC, [id] DESC);
GO

CREATE TRIGGER [trg_import_runs_insert_only] ON [import_runs]
AFTER UPDATE, DELETE
AS
BEGIN
    THROW 51000, 'Import runs are insert-only.', 1;
END;
GO
