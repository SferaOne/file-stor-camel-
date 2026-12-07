select f.*, b.name bucket_name from files_worm f join buckets b on b.id=f.bucket_id where f.uuid=cast(:#${header.fileId} as uuid)
