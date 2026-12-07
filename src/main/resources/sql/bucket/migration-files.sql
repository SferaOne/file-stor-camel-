select uuid,s3_key,size from files_worm
where bucket_id=:#${header.sourceBucketId}
  and status='READY'
order by created_at
limit 1000
