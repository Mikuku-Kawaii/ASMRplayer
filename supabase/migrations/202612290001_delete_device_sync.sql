begin;
grant delete on public.user_sync to authenticated;
create policy delete_own on public.user_sync for delete to authenticated
    using (user_id = (select auth.uid()));
commit;
