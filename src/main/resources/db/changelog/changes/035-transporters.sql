--liquibase formatted sql
--
-- Transporters: the transport contacts the desk already knows.
--
-- A number arrives at Intake from the upload link or the app, and the first question is "who is
-- this?". A transporter is somebody the desk has a relationship with -- an agent or a haulier
-- whose trucks and loads pass through -- recorded once so that their number is recognised the next
-- time it turns up. Intake matches incoming numbers against this table and marks them.
--
-- **Not a company, not a user.** companies own vehicles and users are drivers, owners and staff;
-- a transporter owns nothing here and drives nothing, so putting them in either table would mean
-- every ownership and employment rule had to ask which kind of row it was holding. Nothing
-- references this table, and it references nothing.
--
-- **The number is the key.** mobile is unique, the same rule users follow. alt_mobile is a second
-- number for the same person; that no other transporter already holds it is checked in
-- TransporterService, because a CHECK cannot look at other rows.
--
-- Retired rather than deleted, like every other master: a retired transporter stops being
-- matched at Intake, and their record is still there to be restored.

--changeset vehiclemanagement:39-transporters
--comment transporters: known transport contacts, matched against numbers arriving at intake
--rollback DROP TABLE transporters;

CREATE TABLE transporters (
    id BIGSERIAL,

    name      VARCHAR(120) NOT NULL,
    -- The firm they trade as, when it differs from their own name.
    firm_name VARCHAR(160),

    mobile     VARCHAR(10) NOT NULL,
    alt_mobile VARCHAR(10),

    address VARCHAR(300),
    notes   VARCHAR(2000),

    is_active BOOLEAN NOT NULL DEFAULT TRUE,

    recorded_by VARCHAR(128),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_transporters PRIMARY KEY (id),
    CONSTRAINT ck_transporters_name       CHECK (btrim(name) <> ''),
    CONSTRAINT ck_transporters_mobile     CHECK (mobile ~ '^[6-9][0-9]{9}$'),
    CONSTRAINT ck_transporters_alt_mobile CHECK (alt_mobile IS NULL OR alt_mobile ~ '^[6-9][0-9]{9}$'),
    CONSTRAINT ck_transporters_alt_differs CHECK (alt_mobile IS NULL OR alt_mobile <> mobile),
    CONSTRAINT uq_transporters_mobile UNIQUE (mobile)
);

CREATE TRIGGER trg_transporters_updated BEFORE UPDATE ON transporters
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

-- mobile is already indexed by its unique constraint; this is for the second number.
CREATE INDEX idx_transporters_alt_mobile ON transporters (alt_mobile) WHERE alt_mobile IS NOT NULL;

COMMENT ON TABLE transporters IS
    'Known transport contacts. Intake marks an incoming number that matches one. Nothing '
    'references this table.';
