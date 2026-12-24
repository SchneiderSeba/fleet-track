-- Only a disposable demo database.
INSERT INTO organizations(id,name) VALUES ('purchase-pages-other','Purchasing other tenant');
INSERT INTO users(organization_id,email,password_hash,role)
VALUES ('purchase-pages-other','purchase-page-external@fleettrack.local',
  (SELECT password_hash FROM users WHERE organization_id='demo' AND email='admin@fleettrack.local'),'ADMIN');

DO $$
DECLARE
  item bigint;
  loc bigint;
  supplier_a bigint;
  supplier_b bigint;
  other_item bigint;
  other_loc bigint;
  other_supplier bigint;
BEGIN
  INSERT INTO inventory_items(organization_id,sku,name,unit) VALUES
    ('demo','pages-sku','Paged purchase filter fixture','ea') RETURNING id INTO item;
  INSERT INTO inventory_locations(organization_id,name) VALUES ('demo','Pages depot') RETURNING id INTO loc;
  INSERT INTO inventory_suppliers(organization_id,name,created_by) VALUES ('demo','Pages Alpha','fixture') RETURNING id INTO supplier_a;
  INSERT INTO inventory_suppliers(organization_id,name,created_by) VALUES ('demo','Pages Beta','fixture') RETURNING id INTO supplier_b;
  INSERT INTO inventory_purchase_orders(organization_id,supplier_id,item_id,location_id,ordered,received,unit_cost,expected_date,created_by)
    SELECT 'demo',CASE WHEN n%2=0 THEN supplier_b ELSE supplier_a END,item,loc,5,
      CASE WHEN n<=215 THEN 0 ELSE 5 END,2,
      CASE WHEN n%2=0 THEN DATE '2030-01-03' ELSE DATE '2030-01-02' END,'fixture'
    FROM generate_series(1,227) n ORDER BY n;
  INSERT INTO inventory_items(organization_id,sku,name,unit) VALUES
    ('purchase-pages-other','pages-sku','Paged purchase filter fixture','ea') RETURNING id INTO other_item;
  INSERT INTO inventory_locations(organization_id,name) VALUES ('purchase-pages-other','Pages depot') RETURNING id INTO other_loc;
  INSERT INTO inventory_suppliers(organization_id,name,created_by) VALUES
    ('purchase-pages-other','Pages Alpha','fixture') RETURNING id INTO other_supplier;
  INSERT INTO inventory_purchase_orders(organization_id,supplier_id,item_id,location_id,ordered,unit_cost,expected_date,created_by)
    VALUES ('purchase-pages-other',other_supplier,other_item,other_loc,5,2,'2030-01-02','fixture');
END $$;
