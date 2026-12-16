CREATE TABLE inventory_suppliers (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    organization_id text NOT NULL REFERENCES organizations(id),
    name text NOT NULL,
    contact text,
    created_by text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (organization_id,id)
);
CREATE UNIQUE INDEX inventory_supplier_name_unique ON inventory_suppliers(organization_id,lower(name));

CREATE TABLE inventory_purchase_orders (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    organization_id text NOT NULL REFERENCES organizations(id),
    supplier_id bigint NOT NULL,
    item_id bigint NOT NULL,
    location_id bigint NOT NULL,
    ordered numeric(15,3) NOT NULL CHECK (ordered>0),
    received numeric(15,3) NOT NULL DEFAULT 0 CHECK (received>=0 AND received<=ordered),
    unit_cost numeric(15,4) NOT NULL CHECK (unit_cost>=0),
    expected_date date NOT NULL,
    created_by text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(organization_id,id),
    FOREIGN KEY(organization_id,supplier_id) REFERENCES inventory_suppliers(organization_id,id),
    FOREIGN KEY(organization_id,item_id) REFERENCES inventory_items(organization_id,id),
    FOREIGN KEY(organization_id,location_id) REFERENCES inventory_locations(organization_id,id)
);
CREATE INDEX inventory_orders_org ON inventory_purchase_orders(organization_id,id DESC);
CREATE TABLE inventory_purchase_receipts (
    organization_id text NOT NULL,
    order_id bigint NOT NULL,
    operation_id uuid NOT NULL,
    quantity numeric(15,3) NOT NULL CHECK (quantity>0),
    received_by text NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (organization_id,order_id,operation_id),
    FOREIGN KEY (organization_id,order_id) REFERENCES inventory_purchase_orders(organization_id,id)
);

CREATE TABLE inventory_alerts (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id text NOT NULL REFERENCES organizations(id),
    item_id bigint NOT NULL,
    item_name text NOT NULL,
    quantity numeric NOT NULL,
    minimum_stock numeric NOT NULL,
    opened_at timestamptz NOT NULL DEFAULT now(),
    acknowledged_at timestamptz,
    acknowledged_by text,
    closed_at timestamptz
);
CREATE UNIQUE INDEX inventory_alerts_one_open ON inventory_alerts(organization_id,item_id) WHERE closed_at IS NULL;
CREATE INDEX inventory_alerts_history ON inventory_alerts(organization_id,opened_at DESC);
CREATE FUNCTION evaluate_inventory_alerts() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF NOT pg_try_advisory_xact_lock(60416,19) THEN RETURN; END IF;
    WITH stock AS MATERIALIZED (
        SELECT i.organization_id,i.id,i.name,i.minimum_stock,coalesce(sum(b.quantity),0) AS quantity
        FROM inventory_items i LEFT JOIN inventory_balances b ON b.organization_id=i.organization_id AND b.item_id=i.id
        GROUP BY i.id,i.organization_id,i.name,i.minimum_stock
    ), closed AS (
        UPDATE inventory_alerts a SET closed_at=now(),
            quantity=coalesce(s.quantity,a.quantity),minimum_stock=coalesce(s.minimum_stock,a.minimum_stock)
        FROM inventory_alerts t LEFT JOIN stock s ON s.organization_id=t.organization_id AND s.id=t.item_id
        WHERE a.id=t.id AND t.closed_at IS NULL AND (s.id IS NULL OR s.quantity>=s.minimum_stock)
    )
    INSERT INTO inventory_alerts(organization_id,item_id,item_name,quantity,minimum_stock)
    SELECT organization_id,id,name,quantity,minimum_stock FROM stock WHERE quantity<minimum_stock
    ON CONFLICT(organization_id,item_id) WHERE closed_at IS NULL DO UPDATE
    SET item_name=excluded.item_name,quantity=excluded.quantity,minimum_stock=excluded.minimum_stock
    WHERE (inventory_alerts.item_name,inventory_alerts.quantity,inventory_alerts.minimum_stock)
       IS DISTINCT FROM (excluded.item_name,excluded.quantity,excluded.minimum_stock);
END;
$$;
