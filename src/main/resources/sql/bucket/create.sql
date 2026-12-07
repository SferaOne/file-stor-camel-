insert into buckets(id,name,alias,policy_id,endpoint,region,current_size,object_count,priority,read_only,is_active,created_at)
values (:#${header.newBucketId}, :#${header.bucketName}, :#${header.bucketAlias}, :#${header.policyId}, '', :#${header.region}, 0, 0, :#${header.priority}, false, true, now())
