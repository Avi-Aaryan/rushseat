CREATE TABLE IF NOT EXISTS seat (
    show_id UUID NOT NULL,
    code VARCHAR(3) NOT NULL,
    state VARCHAR(9) NOT NULL CHECK(state IN ('AVAILABLE','HELD','BOOKED')),
    ticket UUID,
    expires_ms BIGINT,
    revision INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (show_id, code),
    CHECK ((state='AVAILABLE' AND ticket IS NULL AND expires_ms IS NULL)
        OR (state='HELD' AND ticket IS NOT NULL AND expires_ms IS NOT NULL)
        OR (state='BOOKED' AND ticket IS NOT NULL AND expires_ms IS NULL))
);

-- Receipts are scoped to a single seat. A lost response can be replayed.
CREATE TABLE IF NOT EXISTS receipt (
    show_id UUID NOT NULL, code VARCHAR(3) NOT NULL, request_id UUID NOT NULL,
    ticket UUID, expires_ms BIGINT,
    PRIMARY KEY (show_id, code, request_id),
    FOREIGN KEY (show_id, code) REFERENCES seat(show_id, code)
);

CREATE TABLE IF NOT EXISTS transition (
    show_id UUID NOT NULL, code VARCHAR(3) NOT NULL, revision INTEGER NOT NULL,
    kind VARCHAR(9) NOT NULL CHECK(kind IN ('HELD','EXPIRED','BOOKED')),
    ticket UUID NOT NULL, at_ms BIGINT NOT NULL, expires_ms BIGINT,
    PRIMARY KEY (show_id, code, revision),
    FOREIGN KEY (show_id, code) REFERENCES seat(show_id, code)
);
