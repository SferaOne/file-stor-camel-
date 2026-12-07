insert into files_worm(uuid,filename,content_type,size,checksum,status,entity_type,entity_id,tags,bucket_id,s3_key,worm_policy,created_at)
values (:#${header.fileId}, :#${header.filename}, :#${header.contentType}, :#${header.fileSize}, :#${header.checksum}, 'UPLOADING',
        :#${header.entityType}, :#${header.entityId}, cast(:#${header.tagsJson} as jsonb), :#${header.bucketId}, :#${header.s3Key}, cast(:#${header.wormJson} as jsonb), now())
