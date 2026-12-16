CREATE TABLE inventory_equipment (
 id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
 organization_id text NOT NULL REFERENCES organizations,
 item_id bigint NOT NULL,
 location_id bigint NOT NULL,
 serial text NOT NULL CHECK (length(serial) BETWEEN 1 AND 120),
 available boolean NOT NULL DEFAULT true,
 condition text NOT NULL DEFAULT 'GOOD' CHECK (condition IN ('GOOD','WORN','DAMAGED')),
 created_at timestamptz NOT NULL DEFAULT now(),
 created_by bigint NOT NULL,
 UNIQUE (organization_id,id),
 FOREIGN KEY (organization_id,item_id) REFERENCES inventory_items (organization_id,id),
 FOREIGN KEY (organization_id,location_id) REFERENCES inventory_locations (organization_id,id),
 FOREIGN KEY (organization_id,created_by) REFERENCES users (organization_id,id)
);
CREATE UNIQUE INDEX equipment_unique_serial ON inventory_equipment(organization_id,lower(serial));

CREATE TABLE equipment_assignments (
 id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
 organization_id text NOT NULL REFERENCES organizations,
 equipment_id bigint NOT NULL,
 driver_id bigint NOT NULL,
 issued_by bigint NOT NULL,
 issued_at timestamptz NOT NULL DEFAULT now(),
 issue_reason text NOT NULL CHECK (length(issue_reason) BETWEEN 1 AND 500),
 received_at timestamptz,
 receipt_condition text CHECK (receipt_condition IN ('GOOD','WORN','DAMAGED')),
 receipt_note text,
 receipt_photo bytea CHECK (octet_length(receipt_photo) <= 2097152),
 returned_at timestamptz,
 return_condition text CHECK (return_condition IN ('GOOD','WORN','DAMAGED')),
 return_note text,
 return_photo bytea CHECK (octet_length(return_photo) <= 2097152),
 CHECK (returned_at IS NULL OR received_at IS NOT NULL),
 FOREIGN KEY (organization_id,equipment_id) REFERENCES inventory_equipment (organization_id,id),
 FOREIGN KEY (organization_id,driver_id) REFERENCES users (organization_id,id),
 FOREIGN KEY (organization_id,issued_by) REFERENCES users (organization_id,id)
);
CREATE UNIQUE INDEX equipment_single_assignment ON equipment_assignments(organization_id,equipment_id) WHERE returned_at IS NULL;
CREATE INDEX equipment_driver_history ON equipment_assignments(organization_id,driver_id,id DESC);
