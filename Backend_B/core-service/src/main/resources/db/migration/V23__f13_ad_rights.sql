-- F13 partnership ad code and ad rights (docs/features/f13-partnership-ad-code-plan.md).

-- One row per approved job whose brief includes ad rights. Created in the approval transaction. Outlives the job: the
-- job closes when the creator is paid, the licence runs 30-90 days (or longer when extended).
CREATE TABLE job_ad_rights (
    job_id             uuid         PRIMARY KEY REFERENCES jobs (id),
    creator_id         uuid         NOT NULL,              -- whose video and handle the licence covers
    brand_org_id       uuid         NOT NULL,
    creator_fee_paise  bigint       NOT NULL CHECK (creator_fee_paise >= 0), -- the job's fee, for extension prices
    starts_at          timestamptz  NOT NULL,              -- approval (decision 1)
    ends_at            timestamptz  NOT NULL,              -- end of the last period (extensions move it)
    code               varchar(256),                       -- the partnership ad code; null until pasted or once wiped
    code_saved_at      timestamptz,
    code_saved_by      uuid,
    code_saved_role    varchar(16),
    code_due_at        timestamptz  NOT NULL,              -- approval + 2 working days
    code_chased_at     timestamptz,                        -- creator reminded and ops told, once
    expiry_notice_at   timestamptz,                        -- "ends in 7 days" sent (reset by an extension)
    ended_notice_at    timestamptz,                        -- "rights ended" sent
    wipe_after         timestamptz  NOT NULL,              -- ends_at + 30 days, or ends_at after account deletion
    code_wiped_at      timestamptz,                        -- the code is gone; nothing more happens to this row
    creator_deleted_at timestamptz,                        -- her account was deleted: no extensions, early wipe
    created_at         timestamptz  NOT NULL,
    updated_at         timestamptz  NOT NULL,
    CHECK (ends_at > starts_at),
    CHECK (code IS NULL OR code_saved_at IS NOT NULL),
    CHECK (code_wiped_at IS NULL OR code IS NULL)
);
-- A creator's licences ("my videos in ads"), newest end first.
CREATE INDEX job_ad_rights_creator_idx ON job_ad_rights (creator_id, ends_at DESC);
-- The ops queue: codes still missing, by due time. ends_at is included so the overview's overdue count is an
-- index-only scan (measured on 500k licences: 39 ms reading the table, 3.5 ms with it).
CREATE INDEX job_ad_rights_code_missing_idx ON job_ad_rights (code_due_at, job_id) INCLUDE (ends_at)
    WHERE code IS NULL AND code_wiped_at IS NULL;
-- Sweep (a): missing and not chased yet (chased rows leave this index, so the sweep never walks past them).
CREATE INDEX job_ad_rights_chase_idx ON job_ad_rights (code_due_at)
    WHERE code IS NULL AND code_chased_at IS NULL AND code_wiped_at IS NULL;
-- Sweep (b): "ends in 7 days" not sent yet.
CREATE INDEX job_ad_rights_expiry_idx ON job_ad_rights (ends_at) WHERE expiry_notice_at IS NULL AND ended_notice_at IS NULL;
-- Sweep (c): ended, notice not sent yet.
CREATE INDEX job_ad_rights_ended_idx ON job_ad_rights (ends_at) WHERE ended_notice_at IS NULL;
-- Sweep (d): code to wipe.
CREATE INDEX job_ad_rights_wipe_idx ON job_ad_rights (wipe_after) WHERE code_wiped_at IS NULL;

-- G-B10: a brand asks to extend the rights; Backend A's checkout invoices it (F4); once paid, a period is added and
-- the creator's share is recorded for F8 to pay. At most one open request per job.
CREATE TABLE ad_rights_extensions (
    id                  uuid         PRIMARY KEY,
    job_id              uuid         NOT NULL REFERENCES job_ad_rights (job_id),
    days                integer      NOT NULL CHECK (days IN (30, 60, 90)),
    creator_share_paise bigint       NOT NULL CHECK (creator_share_paise > 0), -- what the creator is paid (F8)
    loofie_fee_paise    bigint       NOT NULL CHECK (loofie_fee_paise >= 0),   -- quote; GST is on Backend A's invoice
    percent_per_30_days integer      NOT NULL,                                 -- the price rule used, kept with it
    status              varchar(10)  NOT NULL CHECK (status IN ('REQUESTED', 'PAID', 'WITHDRAWN', 'EXPIRED')),
    requested_by        uuid         NOT NULL,
    requested_at        timestamptz  NOT NULL,
    closed_at           timestamptz,
    CHECK ((status = 'REQUESTED') = (closed_at IS NULL))
);
CREATE UNIQUE INDEX ad_rights_extensions_one_open ON ad_rights_extensions (job_id) WHERE status = 'REQUESTED';
CREATE INDEX ad_rights_extensions_job_idx ON ad_rights_extensions (job_id, requested_at);

-- Every licence period of a job, in order: the original one, then each paid extension. Append-only.
CREATE TABLE ad_rights_periods (
    job_id       uuid         NOT NULL REFERENCES job_ad_rights (job_id),
    seq          smallint     NOT NULL CHECK (seq >= 1),
    starts_at    timestamptz  NOT NULL,
    ends_at      timestamptz  NOT NULL,
    days         integer      NOT NULL CHECK (days >= 1),
    source       varchar(10)  NOT NULL CHECK (source IN ('ORIGINAL', 'EXTENSION')),
    extension_id uuid         REFERENCES ad_rights_extensions (id),
    created_at   timestamptz  NOT NULL,
    PRIMARY KEY (job_id, seq),
    CHECK (ends_at > starts_at),
    CHECK ((source = 'EXTENSION') = (extension_id IS NOT NULL))
);

CREATE FUNCTION ad_rights_periods_reject_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'ad_rights_periods is append-only: % rejected', TG_OP
        USING ERRCODE = 'insufficient_privilege';
END;
$$;
CREATE TRIGGER ad_rights_periods_no_update_delete BEFORE UPDATE OR DELETE ON ad_rights_periods
    FOR EACH ROW EXECUTE FUNCTION ad_rights_periods_reject_change();
CREATE TRIGGER ad_rights_periods_no_truncate BEFORE TRUNCATE ON ad_rights_periods
    FOR EACH STATEMENT EXECUTE FUNCTION ad_rights_periods_reject_change();
