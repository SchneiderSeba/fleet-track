-- Protect the meaning of existing balances, movements, serials and orders,
-- including an older API instance during a rolling deployment. No row rewrite.
CREATE FUNCTION prevent_inventory_unit_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.unit IS DISTINCT FROM OLD.unit THEN
        RAISE EXCEPTION USING ERRCODE='FT409',
          MESSAGE='The unit of measure is fixed when an item is created.';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER inventory_unit_immutable BEFORE UPDATE OF unit ON inventory_items
FOR EACH ROW EXECUTE FUNCTION prevent_inventory_unit_change();
