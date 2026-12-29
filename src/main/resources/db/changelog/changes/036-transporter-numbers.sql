--liquibase formatted sql
--
-- A transporter may have up to four numbers, not two.
--
-- Migration 035 gave a transporter a main number and one other, as two columns. The desk needs
-- four, and a third and fourth column would have been the same mistake twice: every query that
-- asks "whose number is this?" would have to look in each of them. The numbers move to a table of
-- their own, one row per number, and the two columns are dropped.
--
-- **The database holds both rules.**
--   * UNIQUE (mobile): a number belongs to one transporter, whichever position it is in. This used
--     to be a check in TransporterService that could not see a race; it is now a constraint.
--   * position is 1 to 4 and (transporter_id, position) is the key, so a fifth number cannot be
--     stored however it arrives.
-- Position 1 is the number listed first. It carries no other meaning.
--
-- Existing rows keep their numbers: the main number becomes position 1 and the other, if there
-- was one, position 2. Dropping a column drops the constraints and the index that mention it.
--
-- Rolling back keeps only positions 1 and 2, as the old shape has room for no more.

--changeset vehiclemanagement:40-transporter-numbers
--comment transporter_numbers: up to four numbers per transporter, replacing mobile and alt_mobile
--rollback ALTER TABLE transporters ADD COLUMN mobile VARCHAR(10), ADD COLUMN alt_mobile VARCHAR(10);
--rollback UPDATE transporters t SET mobile = n.mobile FROM transporter_numbers n WHERE n.transporter_id = t.id AND n.position = 1;
--rollback UPDATE transporters t SET alt_mobile = n.mobile FROM transporter_numbers n WHERE n.transporter_id = t.id AND n.position = 2;
--rollback ALTER TABLE transporters ALTER COLUMN mobile SET NOT NULL, ADD CONSTRAINT ck_transporters_mobile CHECK (mobile ~ '^[6-9][0-9]{9}$'), ADD CONSTRAINT ck_transporters_alt_mobile CHECK (alt_mobile IS NULL OR alt_mobile ~ '^[6-9][0-9]{9}$'), ADD CONSTRAINT ck_transporters_alt_differs CHECK (alt_mobile IS NULL OR alt_mobile <> mobile), ADD CONSTRAINT uq_transporters_mobile UNIQUE (mobile);
--rollback CREATE INDEX idx_transporters_alt_mobile ON transporters (alt_mobile) WHERE alt_mobile IS NOT NULL;
--rollback DROP TABLE transporter_numbers;

CREATE TABLE transporter_numbers (
    transporter_id BIGINT      NOT NULL REFERENCES transporters (id) ON DELETE CASCADE,
    position       SMALLINT    NOT NULL,
    mobile         VARCHAR(10) NOT NULL,

    CONSTRAINT pk_transporter_numbers PRIMARY KEY (transporter_id, position),
    CONSTRAINT ck_transporter_numbers_position CHECK (position BETWEEN 1 AND 4),
    CONSTRAINT ck_transporter_numbers_mobile CHECK (mobile ~ '^[6-9][0-9]{9}$'),
    CONSTRAINT uq_transporter_numbers_mobile UNIQUE (mobile)
);

INSERT INTO transporter_numbers (transporter_id, position, mobile)
SELECT id, 1, mobile FROM transporters;

INSERT INTO transporter_numbers (transporter_id, position, mobile)
SELECT id, 2, alt_mobile FROM transporters WHERE alt_mobile IS NOT NULL;

ALTER TABLE transporters DROP COLUMN mobile, DROP COLUMN alt_mobile;

COMMENT ON TABLE transporter_numbers IS
    'Up to four numbers per transporter. A number belongs to one transporter (UNIQUE); position '
    'is the order they were listed in, 1 to 4.';
