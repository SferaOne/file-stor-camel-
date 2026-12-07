update files_worm
set status='DELETING',
    deleted_at=now(),
    deleted_by=:#${header.deletedBy},
    delete_reason=:#${header.deleteReason}
where uuid=cast(:#${header.fileId} as uuid)
  and coalesce((worm_policy->>'legal_hold')::boolean,false)=false
  and (worm_policy->>'retention_until' is null or (worm_policy->>'retention_until')::timestamptz <= now())
