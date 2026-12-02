-- G-X1 creator delivery address (docs/features/g-x1-creator-address-plan.md).
-- Street lines, the creator's name and phone are encrypted by the app (AES-256-GCM, loofie.privacy.address-key):
-- a dump, a support query or a backup shows no address. City, state and PIN stay plain: they are the masked view.

-- The creator's address for next time (pre-fills the job form). Everything encrypted.
CREATE TABLE creator_saved_addresses (
    creator_id  uuid         PRIMARY KEY,
    sealed      bytea        NOT NULL,              -- IV + ciphertext + tag of the whole address (JSON)
    key_id      varchar(16)  NOT NULL,
    updated_at  timestamptz  NOT NULL
);

-- The address one creator gave for one job, with her consent to share it with that brand. One per job and creator;
-- wiped (sealed and plain parts cleared) when she leaves the job, 30 days after the product arrives, or when the
-- job ends without delivery.
CREATE TABLE job_delivery_addresses (
    job_id          uuid         NOT NULL REFERENCES jobs (id),
    creator_id      uuid         NOT NULL,
    brand_org_id    uuid         NOT NULL,             -- the brand the consent names
    sealed          bytea,                             -- name, phone, line 1, line 2 (JSON), encrypted
    key_id          varchar(16),
    city            varchar(80),
    state_code      varchar(2),
    pincode         varchar(6),
    consent_version varchar(40)  NOT NULL,
    consented_at    timestamptz  NOT NULL,
    updated_at      timestamptz  NOT NULL,
    wipe_after      timestamptz,                       -- set at receipt (+30 days) or when the job ends
    wiped_at        timestamptz,
    PRIMARY KEY (job_id, creator_id),
    CHECK ((wiped_at IS NULL) = (sealed IS NOT NULL)),
    CHECK (wiped_at IS NOT NULL OR (city IS NOT NULL AND state_code IS NOT NULL AND pincode IS NOT NULL
                                    AND key_id IS NOT NULL)),
    CHECK (pincode IS NULL OR pincode ~ '^[1-9][0-9]{5}$')
);
-- Wipe sweep: copies due to go.
CREATE INDEX job_delivery_addresses_wipe_idx ON job_delivery_addresses (wipe_after) WHERE wiped_at IS NULL
    AND wipe_after IS NOT NULL;
-- Account deletion: one creator's copies.
CREATE INDEX job_delivery_addresses_creator_idx ON job_delivery_addresses (creator_id) WHERE wiped_at IS NULL;
