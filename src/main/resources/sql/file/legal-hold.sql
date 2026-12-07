update files_worm
set worm_policy=jsonb_set(worm_policy,'{legal_hold}',to_jsonb(cast(:#${header.hold} as boolean)))
where uuid=cast(:#${header.fileId} as uuid)
  and status <> 'DELETED'
