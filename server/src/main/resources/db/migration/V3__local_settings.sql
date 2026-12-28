CREATE TABLE platform_document (
 cluster_id BIGINT NOT NULL,
 doc_key VARCHAR(180) NOT NULL,
 body JSON NOT NULL,
 updated_at DATETIME(3) NOT NULL,
 PRIMARY KEY(cluster_id,doc_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
