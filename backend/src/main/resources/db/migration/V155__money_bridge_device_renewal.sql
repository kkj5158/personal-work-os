alter table money_bridge_devices
    add column renewal_public_key text,
    add column renewal_generation bigint not null default 0,
    add column renewal_request_id uuid,
    add column renewal_last_at timestamptz,
    add column renewal_until timestamptz;
