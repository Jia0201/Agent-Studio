-- Counts only. Do not print identifiers, event contents, bindings or checkpoint bytes.
SELECT COUNT(*) AS missing_messages
FROM runtime_event e
LEFT JOIN runtime_message m ON m.id=e.id AND m.session_key=e.session_key AND m.event_seq=e.event_seq
  AND m.message_type=e.event_type
WHERE e.event_type IN ('user.message', 'agent.message') AND m.id IS NULL;

SELECT COUNT(*) AS invalid_messages
FROM runtime_message m
LEFT JOIN runtime_event e ON e.id=m.id AND e.session_key=m.session_key AND e.event_seq=m.event_seq
  AND e.event_type=m.message_type
LEFT JOIN runtime_session s ON s.id=m.session_key
WHERE e.id IS NULL OR s.id IS NULL OR m.message_type NOT IN ('user.message', 'agent.message');

SELECT COUNT(*) AS invalid_checkpoint_pointers
FROM runtime_session s
LEFT JOIN runtime_checkpoint p ON p.session_key=s.id AND p.checkpoint_seq=s.checkpoint_seq
WHERE (s.checkpoint_seq>0 AND p.id IS NULL) OR s.checkpoint_seq<0 OR s.checkpoint_seq>s.last_seq
   OR (s.checkpoint_cipher IS NOT NULL AND (p.id IS NULL OR p.checkpoint_cipher<>s.checkpoint_cipher));

SELECT COUNT(*) AS invalid_checkpoints
FROM runtime_checkpoint p
LEFT JOIN runtime_session s ON s.id=p.session_key
LEFT JOIN runtime_event e ON e.session_key=p.session_key AND e.event_seq=p.checkpoint_seq
  AND e.event_type='session.run_finished'
LEFT JOIN runtime_run r ON r.session_key=p.session_key AND r.run_id=e.run_id
  AND r.terminal_seq=p.checkpoint_seq AND r.terminal_type='session.run_finished'
WHERE s.id IS NULL OR e.id IS NULL OR r.id IS NULL OR p.checkpoint_seq<>s.checkpoint_seq
   OR p.checkpoint_seq<=0 OR OCTET_LENGTH(p.checkpoint_cipher) NOT BETWEEN 29 AND 4194332;
