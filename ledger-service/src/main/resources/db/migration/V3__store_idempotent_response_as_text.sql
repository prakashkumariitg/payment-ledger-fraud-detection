-- Replays must be byte-identical to the first response. jsonb re-orders keys and drops whitespace,
-- so store the response body exactly as sent. (V1 is already applied, so it is changed here, never edited.)
ALTER TABLE idempotency_keys ALTER COLUMN response_body TYPE text USING response_body::text;
