-- A legacy API executable can remain in service during a rollback. Its
-- enrollment exchange changes the token without updating the renewal columns.
create function money_bridge_clear_legacy_renewal() returns trigger
language plpgsql as $$
begin
    if new.token_hash is distinct from old.token_hash
        and new.renewal_generation = old.renewal_generation then
        new.renewal_public_key := null;
        new.renewal_generation := 0;
        new.renewal_request_id := null;
        new.renewal_last_at := null;
        new.renewal_until := null;
    end if;
    return new;
end;
$$;

create trigger money_bridge_legacy_exchange
    before update of token_hash on money_bridge_devices
    for each row execute function money_bridge_clear_legacy_renewal();
