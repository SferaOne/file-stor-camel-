update buckets set current_size=current_size+:#${header.fileSize}, object_count=object_count+1 where id=:#${header.targetBucketId}
