-- Derived data only. Source audit records and operator-supplied distributions remain independent.
CREATE TABLE audit_latency_bucket (
 cluster_id BIGINT NOT NULL,
 bucket_at DATETIME(3) NOT NULL,
 bins JSON NOT NULL,
 samples BIGINT NOT NULL,
 covered INT NOT NULL,
 expected INT NOT NULL,
 verified BOOLEAN NOT NULL,
 PRIMARY KEY(cluster_id,bucket_at)
) ENGINE=InnoDB;
