-- Keep edit versions independent of JWT revocation. A name-only edit advances
-- the account revision but leaves existing authenticated sessions valid.
ALTER TABLE users ADD COLUMN account_revision integer NOT NULL DEFAULT 0
    CHECK (account_revision >= 0);

-- Advance the version on every account mutation, including session revocation,
-- even when an older backend or maintenance script updates the account fields.
-- Unrelated photo changes do not invalidate an account editor.
CREATE FUNCTION fleet_bump_account_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.account_revision := OLD.account_revision + 1;
    RETURN NEW;
END $$;

CREATE TRIGGER fleet_account_revision BEFORE UPDATE OF
    email, password_hash, role, name, enabled, session_version ON users
    FOR EACH ROW EXECUTE FUNCTION fleet_bump_account_revision();
