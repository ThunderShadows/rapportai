-- Tickets known to support-core, each bound to the customer it belongs to. A write for a ticket is
-- accepted only if the ticket exists and belongs to the session customer; otherwise 404 (missing and
-- foreign look the same, so a caller cannot probe which ticket ids exist). There is no endpoint to
-- create tickets yet: registering tickets at intake is a follow-up. Until then they are inserted by
-- the dev seed (the demo tickets) and by tests.

CREATE TABLE ticket (
    id          text        PRIMARY KEY CHECK (id ~ '\S' AND length(id) <= 128),
    customer_id uuid        NOT NULL REFERENCES customer (id),
    created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX ticket_customer_id_idx ON ticket (customer_id);
