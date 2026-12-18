CREATE INDEX work_shifts_org_page ON work_shifts(organization_id,started_at DESC,id DESC);
CREATE INDEX work_shifts_driver_page ON work_shifts(organization_id,user_id,started_at DESC,id DESC);
CREATE INDEX work_corrections_shift_order ON work_corrections(shift_id,id);
