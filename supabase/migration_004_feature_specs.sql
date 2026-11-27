-- AGT migration 004: the FeatureHost feature_specs table.
--
-- One row per published feature specification version for one host.
-- The publisher inserts a row, reads it back and verifies the exact
-- body, version, hash and signature before it is allowed to point
-- Firebase at the version; the phone fetches rows from here and
-- verifies the Ed25519 signature locally before accepting anything.
-- The table is transport, not trust: RLS is open to anon exactly
-- like the jobs table, and the signature is the integrity boundary.
--
-- The unique (host_id, spec_version) constraint is load-bearing:
-- a version, once published for a host, can never be overwritten or
-- re-published with different content. The publisher uses a plain
-- insert, never an upsert, so a conflict aborts the publish.
create table if not exists feature_specs (
  id uuid primary key default gen_random_uuid(),
  host_id uuid not null references hosts(id) on delete cascade,
  spec_version bigint not null,
  body jsonb not null,
  signature text not null,
  sha256 text not null,
  created_at timestamptz not null default now(),
  unique (host_id, spec_version)
);
create index if not exists feature_specs_host_version_idx
  on feature_specs(host_id, spec_version desc);

alter table feature_specs enable row level security;

drop policy if exists feature_specs_anon on feature_specs;
create policy feature_specs_anon on feature_specs
  for all to anon using (true) with check (true);
