CREATE TABLE IF NOT EXISTS mcp_rate_limit (
    id INT NOT NULL PRIMARY KEY CHECK (id = 1),
    revision INT NOT NULL DEFAULT 0 CHECK (revision >= 0),
    requests_per_second INT NOT NULL DEFAULT 0 CHECK (requests_per_second BETWEEN 0 AND 1000000),
    window_second BIGINT NOT NULL DEFAULT 0 CHECK (window_second >= 0),
    used_count INT NOT NULL DEFAULT 0 CHECK (used_count BETWEEN 0 AND 1000000),
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

INSERT INTO mcp_rate_limit (id) SELECT 1 WHERE NOT EXISTS (SELECT 1 FROM mcp_rate_limit WHERE id = 1);
