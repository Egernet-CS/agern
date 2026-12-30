-- Starting work with a personal MCP token is a right of its own (docs/ARCHITECTURE.md §7 "Personal tokens"). Tokens from before lose it.
ALTER TABLE mcp_tokens ADD COLUMN may_start_work BOOLEAN NOT NULL DEFAULT false;
