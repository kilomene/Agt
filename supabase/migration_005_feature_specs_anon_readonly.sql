-- AGT migration 005: feature_specs becomes read-only for anon.
--
-- This migration supersedes the policy created by
-- migration_004_feature_specs.sql; migration_004 itself is not
-- edited, because applied migration history is never rewritten.
--
-- Why: migration_004 created one policy, feature_specs_anon, for
-- all operations to anon using (true) with check (true). The
-- Ed25519 signature on each spec protects the phone from
-- accepting a forged spec, but it does not protect the table:
-- anyone holding the public anon key (it is baked into the APK)
-- could insert junk rows (including a row with an enormous
-- spec_version, the feed-poisoning vector), update rows, or
-- delete legitimate published specs outright.
--
-- After this migration the anon role can only select. There are
-- deliberately no insert, update or delete policies for anon on
-- this table, so PostgREST refuses every anon write.
--
-- Publishing runs through a trusted publisher path outside the
-- APK: the publisher tooling on the owner's machine, using the
-- service role (which bypasses RLS) or an equivalent trusted
-- credential held only there. The service role key must never
-- appear in the APK, in BuildConfig, or in the app build
-- environment.

drop policy if exists feature_specs_anon on feature_specs;

drop policy if exists feature_specs_anon_select on feature_specs;
create policy feature_specs_anon_select on feature_specs
  for select to anon using (true);
