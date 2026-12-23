-- A committed request is the acknowledgement for the complete transaction,
-- including both ledger rows of a transfer. Existing movements remain intact.
CREATE TABLE inventory_movement_requests (
    organization_id text NOT NULL REFERENCES organizations(id),
    operation_id uuid NOT NULL,
    account_id bigint NOT NULL,
    item_id bigint NOT NULL,
    location_id bigint NOT NULL,
    destination_id bigint,
    kind text NOT NULL CHECK (kind IN ('ENTRY','CONSUME','ADJUST','TRANSFER')),
    quantity numeric(15,3) NOT NULL CHECK (quantity >= 0),
    unit_cost numeric(21,8) CHECK (unit_cost >= 0),
    reason text NOT NULL CHECK (length(reason) BETWEEN 1 AND 300),
    PRIMARY KEY (organization_id,operation_id)
);
