UPDATE files_worm
SET status=:#newStatus
WHERE uuid=:#fileId
  AND status=:#oldStatus;
