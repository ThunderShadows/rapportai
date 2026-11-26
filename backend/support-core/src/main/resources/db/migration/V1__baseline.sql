-- pgvector needs superuser to install, so services/db/init creates it.
-- This migration runs as the non-superuser support_core role and only checks it is there.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'vector') THEN
        RAISE EXCEPTION 'pgvector extension is missing in database %; it must be created by services/db/init',
            current_database();
    END IF;
END
$$;
