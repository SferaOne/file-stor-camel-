select b.*,
       p.transition_to_cold_days,
       p.max_size,
       b.current_size,
       b.last_full_at
from buckets b
join bucket_policies p on p.id=b.policy_id
where b.is_active=true
  and (b.current_size >= p.max_size * 0.85
       or (p.transition_to_cold_days > 0 and b.last_full_at < now() - (p.transition_to_cold_days || ' days')::interval))
