select * from files_worm where uuid=cast(:#${header.fileId} as uuid)
