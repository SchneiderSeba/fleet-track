-- Disposable DB only: exercise the constraint beneath the HTTP API.
BEGIN;
DO $$
DECLARE
    item bigint;
BEGIN
    INSERT INTO inventory_items(organization_id,sku,name,unit)
    VALUES ('demo','unit-trigger-test','Unit trigger fixture','case') RETURNING id INTO item;
    UPDATE inventory_items SET unit='case',name='Renamed' WHERE id=item;
    BEGIN
        UPDATE inventory_items SET unit='each' WHERE id=item;
        RAISE EXCEPTION 'Immutable unit accepted a change';
    EXCEPTION WHEN SQLSTATE 'FT409' THEN NULL;
    END;
    IF NOT EXISTS (SELECT 1 FROM inventory_items WHERE id=item AND unit='case' AND name='Renamed') THEN
        RAISE EXCEPTION 'Immutable unit modified stored values';
    END IF;
END $$;
ROLLBACK;
