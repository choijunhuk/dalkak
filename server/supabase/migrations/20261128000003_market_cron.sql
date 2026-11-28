-- Daily jobs (market design sections 7 and 9). pg_cron runs in UTC.
-- Supabase Cron is this extension; on a hosted project it can also be seen under Integrations > Cron.
create extension if not exists pg_cron;

-- Recount retained installs from the raw install rows.
select cron.schedule('market-retained-installs', '10 3 * * *', $$select public.recompute_retained_installs()$$);

-- Delete anonymous accounts that were idle for 30 days and installed nothing; also trims the call-count table.
select cron.schedule('market-cleanup-anonymous', '30 3 * * *', $$select public.cleanup_anonymous_users()$$);
