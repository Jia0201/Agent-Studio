CREATE PROCEDURE studio_v2_login_admit_v1(
    IN ip_key CHAR(64), IN phone_key CHAR(64), IN bucket_no BIGINT,
    IN challenge_id VARCHAR(64), IN browser_hash CHAR(64), IN submitted_hash CHAR(64),
    IN cookie_matches BOOLEAN, IN phone_no VARCHAR(24)
)
SQL SECURITY INVOKER
admission: BEGIN
    DECLARE attempts INT;
    DECLARE saved_binding, saved_answer CHAR(64);
    DECLARE expiry BIGINT;
    DECLARE EXIT HANDLER FOR SQLEXCEPTION BEGIN ROLLBACK; RESIGNAL; END;
    START TRANSACTION;
    INSERT INTO studio_v2_auth_rate (id,bucket,hits) VALUES (ip_key,bucket_no,1)
        ON DUPLICATE KEY UPDATE hits=IF(bucket=bucket_no,hits+1,1),bucket=bucket_no;
    SELECT hits INTO attempts FROM studio_v2_auth_rate WHERE id=ip_key;
    IF attempts <= 20 THEN
        INSERT INTO studio_v2_auth_rate (id,bucket,hits) VALUES (phone_key,bucket_no,1)
            ON DUPLICATE KEY UPDATE hits=IF(bucket=bucket_no,hits+1,1),bucket=bucket_no;
        SELECT hits INTO attempts FROM studio_v2_auth_rate WHERE id=phone_key;
        IF attempts <= 8 THEN
            SELECT binding_hash,answer_hash,expires_at INTO saved_binding,saved_answer,expiry
              FROM studio_v2_challenge WHERE id=challenge_id FOR UPDATE;
            IF expiry IS NOT NULL THEN
                DELETE FROM studio_v2_challenge WHERE id=challenge_id;
            END IF;
            COMMIT;
            IF expiry IS NULL OR NOT cookie_matches OR saved_binding<>browser_hash OR saved_answer<>submitted_hash THEN
                SELECT 'CAPTCHA_INVALID' AS outcome;
            ELSE
                SELECT 'ADMITTED' AS outcome,expiry AS expires_at,u.id,u.disabled,u.password_hash
                  FROM (SELECT 1) AS anchor LEFT JOIN studio_v2_user u ON u.phone=phone_no;
            END IF;
            LEAVE admission;
        END IF;
    END IF;
    COMMIT;
    SELECT 'RATE_LIMITED' AS outcome;
END
