-- Location-filtered keyset pages without scanning newer movements in other locations.
CREATE INDEX inventory_history_location ON inventory_movements(organization_id,location_id,id DESC);
