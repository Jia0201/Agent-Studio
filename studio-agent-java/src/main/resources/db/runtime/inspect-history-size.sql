-- Read only. Use an isolated copy or an off-peak window; these aggregates scan the journal.
-- Ciphertext sizes exclude indexes, page overhead, binlogs, backups and replicas.
SELECT COUNT(*) AS sessions, COALESCE(SUM(OCTET_LENGTH(binding_cipher)),0) AS binding_bytes
FROM runtime_session;

SELECT COUNT(*) AS runs, COALESCE(SUM(terminal_seq IS NULL),0) AS unsettled
FROM runtime_run;

SELECT COUNT(*) AS messages, COALESCE(SUM(OCTET_LENGTH(e.event_cipher)),0) AS message_bytes
FROM runtime_message m JOIN runtime_event e
ON e.id=m.id AND e.session_key=m.session_key AND e.event_seq=m.event_seq AND e.event_type=m.message_type;

SELECT COUNT(*) AS events, COALESCE(SUM(OCTET_LENGTH(event_cipher)),0) AS all_event_bytes,
       COALESCE(SUM(CASE WHEN event_type='agent.output.delta' THEN OCTET_LENGTH(event_cipher) ELSE 0 END),0) AS delta_bytes
FROM runtime_event;

SELECT COUNT(*) AS checkpoints, COALESCE(SUM(OCTET_LENGTH(checkpoint_cipher)),0) AS checkpoint_bytes,
       COALESCE(MAX(OCTET_LENGTH(checkpoint_cipher)),0) AS largest_checkpoint_bytes
FROM runtime_checkpoint;
