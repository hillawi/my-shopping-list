-- Let realtime deletions reach the app. The app subscribes with a household_id filter, and
-- Realtime matches a DELETE against that filter using only the old row's replica identity. The
-- default identity is just the primary key, so household_id was missing, the filter never matched,
-- and every delete event was silently dropped: deleted items stayed on screen until a restart.
--
-- This doesn't expose deleted items' contents: with RLS enabled, Realtime strips a delete event's
-- old record back down to the primary key before sending it.
alter table shopping_items replica identity full;
