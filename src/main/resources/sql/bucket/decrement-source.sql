update buckets
set current_size=greatest(current_size-:#${header.fileSize},0),
    object_count=greatest(object_count-1,0)
where id=:#${header.sourceBucketId}
