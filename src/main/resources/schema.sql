create table if not exists statement_revision (
    batch text not null,
    source text not null check (source in ('ledger', 'processor')),
    revision integer not null check (revision > 0),
    entries jsonb not null,
    primary key (batch, source, revision)
);

create or replace function reconcile(batch_id text, ledger_rev integer, processor_rev integer)
returns jsonb language sql stable as $$
    with ledger as (
        select revision, entries from statement_revision
        where batch = batch_id and source = 'ledger'
          and (ledger_rev is null or revision = ledger_rev)
        order by revision desc limit 1
    ), processor as (
        select revision, entries from statement_revision
        where batch = batch_id and source = 'processor'
          and (processor_rev is null or revision = processor_rev)
        order by revision desc limit 1
    ), comparison as (
        select coalesce(l.ref, p.ref) as ref, l as ledger_entry, p as processor_entry,
               case when l.ref is null then 'PROCESSOR_ONLY'
                    when p.ref is null then 'LEDGER_ONLY'
                    when l.currency <> p.currency or l.minor <> p.minor then 'MISMATCH'
               end as reason
        from jsonb_to_recordset((select entries from ledger)) l(ref text, currency text, minor bigint)
        full join jsonb_to_recordset((select entries from processor)) p(ref text, currency text, minor bigint)
        using (ref)
    )
    select jsonb_build_object(
        'ledgerRevision', (select revision from ledger),
        'processorRevision', (select revision from processor)
    ) || case when not exists (select from ledger) or not exists (select from processor)
        then '{"status":"INCOMPLETE_FEED"}'::jsonb
        else jsonb_build_object(
            'status', case when count(reason) = 0 then 'MATCHED' else 'BREAKS' end,
            'matched', count(*) - count(reason),
            'breaks', coalesce(jsonb_agg(jsonb_build_object(
                'reason', reason, 'ledger', ledger_entry, 'processor', processor_entry
            ) order by ref collate "C") filter (where reason is not null), '[]'::jsonb)
        )
    end from comparison
$$;
