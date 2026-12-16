CREATE TABLE inventory_items (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    organization_id text NOT NULL REFERENCES organizations(id),
    sku text NOT NULL CHECK (length(sku) BETWEEN 1 AND 48),
    name text NOT NULL CHECK (length(name) BETWEEN 1 AND 120),
    unit text NOT NULL CHECK (length(unit) BETWEEN 1 AND 24),
    minimum_stock numeric(15,3) NOT NULL DEFAULT 0 CHECK (minimum_stock >= 0),
    serialized boolean NOT NULL DEFAULT false,
    UNIQUE (organization_id,id)
);
CREATE UNIQUE INDEX inventory_unique_sku ON inventory_items(organization_id,upper(sku));

CREATE TABLE inventory_locations (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    organization_id text NOT NULL REFERENCES organizations(id),
    name text NOT NULL CHECK (length(name) BETWEEN 1 AND 120),
    vehicle_id text,
    UNIQUE (organization_id,id),
    UNIQUE (organization_id,vehicle_id),
    FOREIGN KEY (organization_id,vehicle_id) REFERENCES vehicles(organization_id,id)
);
CREATE UNIQUE INDEX inventory_unique_depot ON inventory_locations(organization_id,lower(name)) WHERE vehicle_id IS NULL;

CREATE TABLE inventory_balances (
    organization_id text NOT NULL,
    item_id bigint NOT NULL,
    location_id bigint NOT NULL,
    quantity numeric(15,3) NOT NULL DEFAULT 0 CHECK (quantity >= 0),
    avg_unit_cost numeric(21,8) CHECK (avg_unit_cost >= 0),
    PRIMARY KEY (organization_id,item_id,location_id),
    FOREIGN KEY (organization_id,item_id) REFERENCES inventory_items(organization_id,id),
    FOREIGN KEY (organization_id,location_id) REFERENCES inventory_locations(organization_id,id)
);

CREATE TABLE inventory_movements (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    organization_id text NOT NULL,
    item_id bigint NOT NULL,
    location_id bigint NOT NULL,
    vehicle_id text,
    delta numeric(15,3) NOT NULL CHECK (delta <> 0),
    balance_after numeric(15,3) NOT NULL CHECK (balance_after >= 0),
    kind text NOT NULL CHECK (kind IN
        ('ENTRY','CONSUME','ADJUST','TRANSFER_IN','TRANSFER_OUT','PURCHASE','EQUIPMENT_IN','EQUIPMENT_OUT')),
    actor text NOT NULL,
    reason text NOT NULL CHECK (length(reason) BETWEEN 1 AND 300),
    unit_cost numeric(21,8) CHECK (unit_cost >= 0),
    changed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (organization_id,item_id) REFERENCES inventory_items(organization_id,id),
    FOREIGN KEY (organization_id,location_id) REFERENCES inventory_locations(organization_id,id)
);
CREATE INDEX inventory_history ON inventory_movements(organization_id,id DESC);
CREATE INDEX inventory_vehicle_cost ON inventory_movements(organization_id,vehicle_id) WHERE kind='CONSUME';

-- Lock catalog first to serialize quantity changes and prevent lost updates and
-- opposite-direction transfer deadlocks. All balance writers use this function.
CREATE FUNCTION inventory_change(p_org text,p_item bigint,p_location bigint,p_delta numeric,p_kind text,
                                 p_actor text,p_reason text,p_unit_cost numeric DEFAULT NULL)
RETURNS numeric LANGUAGE plpgsql AS $$
DECLARE
    serial_only boolean;
    linked_vehicle text;
    old_quantity numeric;
    old_cost numeric;
    new_quantity numeric;
    new_cost numeric;
BEGIN
    SELECT serialized INTO serial_only FROM inventory_items WHERE organization_id=p_org AND id=p_item FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION USING ERRCODE='FT404', MESSAGE='Inventory item not found.'; END IF;
    SELECT vehicle_id INTO linked_vehicle FROM inventory_locations WHERE organization_id=p_org AND id=p_location;
    IF NOT FOUND THEN RAISE EXCEPTION USING ERRCODE='FT404', MESSAGE='Inventory location not found.'; END IF;
    IF p_delta IS NULL OR p_delta=0 OR abs(p_delta)>=1000000000000 OR scale(p_delta)>3 OR
       (p_unit_cost IS NOT NULL AND (p_unit_cost<0 OR p_unit_cost>=10000000000000 OR scale(p_unit_cost)>8)) THEN
        RAISE EXCEPTION USING ERRCODE='FT400', MESSAGE='Invalid inventory quantity or unit cost.';
    END IF;
    IF serial_only AND NOT ((p_kind='EQUIPMENT_IN' AND p_delta=1) OR (p_kind='EQUIPMENT_OUT' AND p_delta=-1))
       OR NOT serial_only AND p_kind IN ('EQUIPMENT_IN','EQUIPMENT_OUT') THEN
        RAISE EXCEPTION USING ERRCODE='FT400', MESSAGE='Serialized equipment must be moved by serial number.';
    END IF;
    INSERT INTO inventory_balances(organization_id,item_id,location_id)
    VALUES(p_org,p_item,p_location) ON CONFLICT DO NOTHING;
    SELECT quantity,avg_unit_cost INTO old_quantity,old_cost FROM inventory_balances
      WHERE organization_id=p_org AND item_id=p_item AND location_id=p_location FOR UPDATE;
    new_quantity := old_quantity+p_delta;
    IF new_quantity<0 THEN RAISE EXCEPTION USING ERRCODE='FT409', MESSAGE='Not enough stock at this location.'; END IF;
    IF new_quantity>=1000000000000 THEN RAISE EXCEPTION USING ERRCODE='FT400', MESSAGE='Stock quantity exceeds the maximum.'; END IF;
    new_cost := CASE WHEN new_quantity=0 THEN NULL WHEN p_delta<0 THEN old_cost
        WHEN old_quantity=0 THEN p_unit_cost
        ELSE (old_quantity*old_cost+p_delta*p_unit_cost)/new_quantity END;
    UPDATE inventory_balances SET quantity=new_quantity,avg_unit_cost=new_cost
      WHERE organization_id=p_org AND item_id=p_item AND location_id=p_location;
    INSERT INTO inventory_movements(organization_id,item_id,location_id,vehicle_id,delta,balance_after,kind,actor,reason,unit_cost)
    VALUES(p_org,p_item,p_location,linked_vehicle,p_delta,new_quantity,p_kind,p_actor,p_reason,
           CASE WHEN p_delta<0 THEN old_cost ELSE p_unit_cost END);
    RETURN new_quantity;
END;
$$;
