CREATE INDEX operational_incidents_open_page ON operational_incidents(organization_id,opened_at DESC,id DESC) WHERE closed_at IS NULL;
CREATE INDEX operational_incidents_closed_page ON operational_incidents(organization_id,opened_at DESC,id DESC) WHERE closed_at IS NOT NULL;
CREATE INDEX inventory_alerts_page ON inventory_alerts(organization_id,opened_at DESC,id DESC);
CREATE INDEX inventory_alerts_open_page ON inventory_alerts(organization_id,opened_at DESC,id DESC) WHERE closed_at IS NULL;
CREATE INDEX inventory_alerts_closed_page ON inventory_alerts(organization_id,opened_at DESC,id DESC) WHERE closed_at IS NOT NULL;
