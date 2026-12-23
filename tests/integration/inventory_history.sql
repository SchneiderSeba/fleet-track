-- Synthetic ledger fixture; use ONLY a disposable demo database.
INSERT INTO organizations(id,name) VALUES ('inventory-history-other','History other org');
INSERT INTO users(organization_id,email,password_hash,role)
VALUES ('inventory-history-other','inventory-history-external@fleettrack.local',
  (SELECT password_hash FROM users WHERE organization_id='demo' AND email='admin@fleettrack.local'),'ADMIN');

DO $$
DECLARE
  item bigint;
  target bigint;
  crowded bigint;
  other_item bigint;
  other_loc bigint;
BEGIN
  INSERT INTO inventory_items(organization_id,sku,name,unit,minimum_stock,serialized)
    VALUES ('demo','history-test','History fixture','each',0,false) RETURNING id INTO item;
  INSERT INTO inventory_locations(organization_id,name)
    VALUES ('demo','Older history fixture') RETURNING id INTO target;
  INSERT INTO inventory_locations(organization_id,name)
    VALUES ('demo','Crowded history fixture') RETURNING id INTO crowded;
  FOR n IN 1..58 LOOP
    PERFORM inventory_change('demo',item,target,1,'ENTRY','fixture','old-'||n,NULL);
  END LOOP;
  FOR n IN 1..120 LOOP
    PERFORM inventory_change('demo',item,crowded,1,'ENTRY','fixture','crowded-'||n,NULL);
  END LOOP;
  -- Same timestamp on every fixture record; the ledger id is the canonical order.
  UPDATE inventory_movements SET changed_at='2026-01-01 10:00:00+00'
    WHERE organization_id='demo' AND item_id=item;
  INSERT INTO inventory_items(organization_id,sku,name,unit,minimum_stock,serialized)
    VALUES ('inventory-history-other','other','Other history','each',0,false) RETURNING id INTO other_item;
  INSERT INTO inventory_locations(organization_id,name)
    VALUES ('inventory-history-other','Other location fixture') RETURNING id INTO other_loc;
  PERFORM inventory_change('inventory-history-other',other_item,other_loc,1,'ENTRY','fixture','private-other',NULL);
END $$;
