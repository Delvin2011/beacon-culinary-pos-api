-- T3-2: customer management from the vendor portal (docs/2026-12-01-customer-management.md).

-- The provisioning worker's queue: what the portal asked for, one request at a time per customer. PROVISION builds a new
-- customer (database, logins, schema, first admin, then ACTIVE); MIGRATE updates its database (T1-4). A worker claims a
-- QUEUED request, or a RUNNING one whose lease has run out (its worker stopped), and renews the lease before each stage.
-- stage: the stage running or last reached. message: never a secret. The first admin's name and email are needed only
-- until the request succeeds, and are cleared then.
CREATE TABLE [provisioning_requests] (
    [id]                BIGINT IDENTITY(1,1) NOT NULL CONSTRAINT [PK_provisioning_requests] PRIMARY KEY,
    [tenant_id]         BIGINT          NOT NULL CONSTRAINT [FK_provisioning_requests_tenant] REFERENCES [tenants] ([id]),
    [kind]              VARCHAR(20)     NOT NULL CONSTRAINT [CK_provisioning_requests_kind] CHECK ([kind] IN ('PROVISION', 'MIGRATE')),
    [state]             VARCHAR(20)     NOT NULL CONSTRAINT [CK_provisioning_requests_state]
                        CHECK ([state] IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    [stage]             VARCHAR(30)     NULL,
    [requested_by]      NVARCHAR(100)   NULL,
    [requested_at]      DATETIME2(3)    NOT NULL,
    [worker]            VARCHAR(100)    NULL,
    [lease_until]       DATETIME2(3)    NULL,
    [attempts]          INT             NOT NULL CONSTRAINT [DF_provisioning_requests_attempts] DEFAULT 0,
    [finished_at]       DATETIME2(3)    NULL,
    [message]           NVARCHAR(1000)  NULL,
    [first_admin_name]  NVARCHAR(255)   NULL,
    [first_admin_email] NVARCHAR(255)   NULL,
    CONSTRAINT [CK_provisioning_requests_running_has_lease] CHECK ([state] <> 'RUNNING' OR ([worker] IS NOT NULL AND [lease_until] IS NOT NULL))
);
GO

-- At most one open request per customer: a second "create" or "update" waits for the first to finish.
CREATE UNIQUE INDEX [UX_provisioning_requests_one_open] ON [provisioning_requests] ([tenant_id])
    WHERE [state] IN ('QUEUED', 'RUNNING');
GO

-- The worker's next request: oldest first.
CREATE INDEX [IX_provisioning_requests_state] ON [provisioning_requests] ([state], [requested_at]);
GO

-- Each stage of a request is a provisioning_runs row (action PROVISION_<STAGE>), linked to its request.
ALTER TABLE [provisioning_runs] ADD [request_id] BIGINT NULL
    CONSTRAINT [FK_provisioning_runs_request] REFERENCES [provisioning_requests] ([id]);
GO

-- The operator's own words for a suspend or an archive (operator_audit.reason stays a fixed code). Never a secret.
ALTER TABLE [operator_audit] ADD [detail] NVARCHAR(500) NULL;
GO

-- More names no customer can have (CustomerNames.RESERVED): addresses the platform may use for itself.
ALTER TABLE [tenants] DROP CONSTRAINT [CK_tenants_slug_not_reserved];
GO
ALTER TABLE [tenants] ADD CONSTRAINT [CK_tenants_slug_not_reserved]
    CHECK ([slug] NOT IN ('admin', 'api', 'www', 'portal', 'platform', 'app', 'auth', 'login', 'sso', 'status', 'mail',
                          'static', 'cdn', 'assets', 'help', 'support', 'docs', 'billing', 'internal'));
GO
