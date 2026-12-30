-- Devices and payees of confirmed frauds (FR-54). Prahari keeps a copy in memory, so decisions never read this.
--
-- Rows stay for ever: a removed entry still tells back-tests who was on the list at which time. The same request
-- cannot add anybody twice, so an outcome that is read again after a crash does not undo a removal.

CREATE TABLE blocklist_entries (
    entry_id   BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind       TEXT        NOT NULL CHECK (kind IN ('DEVICE', 'PAYEE')),
    entity_id  TEXT        NOT NULL,
    request_id TEXT        NOT NULL,   -- the payment that was a fraud
    added_at   TIMESTAMPTZ NOT NULL,
    removed_at TIMESTAMPTZ,
    removed_by TEXT,                   -- name of the API key
    CHECK ((removed_at IS NULL) = (removed_by IS NULL)),
    CHECK (removed_at >= added_at),
    UNIQUE (kind, entity_id, request_id)
);

CREATE UNIQUE INDEX blocklist_one_active ON blocklist_entries (kind, entity_id) WHERE removed_at IS NULL;
