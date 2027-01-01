-- Every personal MCP token expires (docs/ARCHITECTURE.md §7 "Personal tokens"); those without a date get 90 days from now.
UPDATE mcp_tokens SET expires_at = now() + interval '90 days' WHERE expires_at IS NULL;
ALTER TABLE mcp_tokens ALTER COLUMN expires_at SET NOT NULL;
