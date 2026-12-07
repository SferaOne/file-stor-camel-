alter table files_worm
add constraint files_status_check
check (status in ('CREATED','UPLOADING','READY','DELETING','DELETED','ERROR'));

create unique index if not exists idx_one_default_bucket
on buckets(priority)
where priority = 0;

create table if not exists audit_event(
 id bigserial primary key,
 object_id uuid,
 operation varchar(50) not null,
 status varchar(20) not null,
 message text,
 created_at timestamptz not null default now()
);
