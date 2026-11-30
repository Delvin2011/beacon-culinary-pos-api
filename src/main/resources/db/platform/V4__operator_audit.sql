-- T3-1: the operators' audit log (docs/2026-11-30-operator-sign-in.md). A row for every operator sign-in, refused or
-- failed sign-in and sign-out; T3-2 adds one for every portal write. Never a secret, a token, an authorisation code or
-- a cookie: the operator as Entra's object id, name and email, and a fixed reason code, never a message.
CREATE TABLE [operator_audit] (
    [id]                 BIGINT IDENTITY(1,1) NOT NULL CONSTRAINT [PK_operator_audit] PRIMARY KEY,
    [occurred_at]        DATETIME2(3)   NOT NULL,
    [operator_object_id] VARCHAR(36)    NULL,
    [operator_name]      NVARCHAR(256)  NULL,
    [operator_email]     NVARCHAR(320)  NULL,
    [action]             VARCHAR(40)    NOT NULL,
    [target]             NVARCHAR(128)  NULL,
    [result]             VARCHAR(20)    NOT NULL
        CONSTRAINT [CK_operator_audit_result] CHECK ([result] IN ('SUCCEEDED', 'REFUSED', 'FAILED')),
    [reason]             VARCHAR(64)    NULL,
    [request_id]         VARCHAR(64)    NULL
);
GO
CREATE INDEX [IX_operator_audit_occurred] ON [operator_audit] ([occurred_at] DESC, [id] DESC);
GO
