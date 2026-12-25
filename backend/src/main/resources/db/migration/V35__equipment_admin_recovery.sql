-- An administrative recovery is a separately attributed physical return, not a driver receipt.
ALTER TABLE equipment_assignments
 ADD COLUMN recovered_by bigint,
 ADD COLUMN recovery_reason text,
 ADD CONSTRAINT equipment_recovered_by_fk FOREIGN KEY (organization_id,recovered_by)
   REFERENCES users(organization_id,id),
 ADD CONSTRAINT equipment_recovery_metadata CHECK (
   (recovered_by IS NULL AND recovery_reason IS NULL) OR
   (recovered_by IS NOT NULL AND recovery_reason IS NOT NULL
    AND length(btrim(recovery_reason)) BETWEEN 1 AND 500 AND returned_at IS NOT NULL AND return_condition IS NOT NULL)
 );
ALTER TABLE equipment_assignments DROP CONSTRAINT equipment_assignments_check,
 ADD CONSTRAINT equipment_return_requires_receipt_or_recovery
 CHECK (returned_at IS NULL OR received_at IS NOT NULL OR recovered_by IS NOT NULL);
