ALTER TABLE work_shifts
    ADD COLUMN closure_received_at timestamptz,
    ADD COLUMN gps_permission_denied boolean NOT NULL DEFAULT false,
    ADD COLUMN reviewed_at timestamptz,
    ADD COLUMN reviewed_by bigint REFERENCES users(id),
    ADD COLUMN paid_at timestamptz,
    ADD COLUMN paid_by bigint REFERENCES users(id),
    ADD COLUMN payment_reference text,
    ADD CONSTRAINT work_review_requires_closure CHECK (reviewed_at IS NULL OR ended_at IS NOT NULL),
    ADD CONSTRAINT work_review_actor CHECK ((reviewed_at IS NULL) = (reviewed_by IS NULL)),
    ADD CONSTRAINT work_payment_actor CHECK ((paid_at IS NULL) = (paid_by IS NULL)),
    ADD CONSTRAINT work_payment_requires_review CHECK (
        (paid_at IS NULL AND payment_reference IS NULL)
        OR (paid_at IS NOT NULL AND paid_at >= reviewed_at AND reviewed_at IS NOT NULL AND payment_reference IS NOT NULL
            AND length(btrim(payment_reference)) BETWEEN 1 AND 160)
    );
