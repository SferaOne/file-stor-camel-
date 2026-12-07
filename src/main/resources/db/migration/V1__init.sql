create table if not exists bucket_policies(
 id varchar(100) primary key, storage_class varchar(50) not null default 'STANDARD', worm_mode varchar(20) not null default '',
 default_retention_days integer not null default 0, max_object_size bigint not null default 52428800,
 transition_to_cold_days integer not null default 0, max_size bigint not null default 107374182400, created_at timestamptz not null default now());
create table if not exists buckets(
 id varchar(100) primary key, name varchar(63) unique not null, alias varchar(100) not null, policy_id varchar(100) references bucket_policies(id),
 endpoint varchar(255), region varchar(100) not null default 'us-east-1', current_size bigint not null default 0, object_count bigint not null default 0,
 last_full_at timestamptz, priority integer not null default 100, read_only boolean not null default false, created_at timestamptz not null default now(), is_active boolean not null default true);
create table if not exists bucket_assignments(id uuid primary key default gen_random_uuid(), bucket_id varchar(100) references buckets(id), conditions jsonb not null default '{}'::jsonb, priority integer not null default 100, is_active boolean not null default true);
create table if not exists files_worm(
 uuid uuid primary key, filename varchar(1024) not null, content_type varchar(255), size bigint not null check(size<=52428800), checksum char(64) not null,
 status varchar(20) not null, entity_type varchar(255), entity_id varchar(255), tags jsonb not null default '[]'::jsonb, bucket_id varchar(100) references buckets(id), s3_key varchar(2048) not null,
 worm_policy jsonb not null default '{}'::jsonb, created_at timestamptz not null, deleted_at timestamptz, deleted_by varchar(255), delete_reason text);
create index if not exists idx_files_bucket_status on files_worm(bucket_id,status);create index if not exists idx_files_created on files_worm(created_at);
create table if not exists file_access_log(id bigserial, file_uuid uuid references files_worm(uuid), action varchar(50) not null, accessed_at timestamptz not null default now(), principal varchar(255)) partition by range(accessed_at);
create table if not exists file_access_log_default partition of file_access_log default;
create table if not exists cleanup_queue(id bigserial primary key,file_uuid uuid references files_worm(uuid), reason text, created_at timestamptz not null default now(), processed_at timestamptz);
insert into bucket_policies(id,storage_class,worm_mode,default_retention_days,max_object_size,transition_to_cold_days,max_size) values
('worm-7y','STANDARD','compliance',2555,52428800,0,107374182400),('hot-30d','STANDARD','',0,52428800,30,107374182400),('cold-archive','GLACIER','',0,52428800,365,107374182400) on conflict do nothing;
-- priority=0 marks the single default bucket used when an upload doesn't specify bucket_name;
-- only one bucket may hold priority 0 or the upload route's default-selection becomes ambiguous.
insert into buckets(id,name,alias,policy_id,region,priority,read_only,is_active) values
('b-worm-01','company-worm-prod-01','worm','worm-7y','us-east-1',100,false,true),('b-hot-01','company-hot-prod-01','hot','hot-30d','us-east-1',0,false,true) on conflict do nothing;
