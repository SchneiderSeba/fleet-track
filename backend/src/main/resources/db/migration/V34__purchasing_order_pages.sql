-- Scope keyset scans to an organization and the filter before returning a page.
-- Existing purchase rows and receipt accounting are untouched.
CREATE INDEX inventory_orders_pending_page ON inventory_purchase_orders(organization_id,id DESC)
    WHERE received<ordered;
CREATE INDEX inventory_orders_received_page ON inventory_purchase_orders(organization_id,id DESC)
    WHERE received=ordered;
CREATE INDEX inventory_orders_supplier_page ON inventory_purchase_orders(organization_id,supplier_id,id DESC);
CREATE INDEX inventory_orders_expected_page ON inventory_purchase_orders(organization_id,expected_date,id DESC);
