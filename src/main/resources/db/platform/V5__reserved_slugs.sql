-- T3-1: names no customer can have (CustomerNames.RESERVED): the platform's own addresses, e.g. admin.pos.optimumscs.com.
ALTER TABLE [tenants] ADD CONSTRAINT [CK_tenants_slug_not_reserved]
    CHECK ([slug] NOT IN ('admin', 'api', 'www', 'portal', 'platform'));
GO
