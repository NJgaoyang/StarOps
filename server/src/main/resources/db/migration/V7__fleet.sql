CREATE TABLE fleet_job (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 site VARCHAR(32) NOT NULL,
 cluster_id BIGINT,
 actor_id BIGINT NOT NULL,
 actor VARCHAR(128) NOT NULL,
 auth_version BIGINT NOT NULL,
 state VARCHAR(16) NOT NULL,
 spec JSON NOT NULL,
 baseline JSON NOT NULL,
 digest CHAR(64) NOT NULL,
 summary VARCHAR(512) NOT NULL,
 steps JSON NOT NULL,
 created DATETIME(3) NOT NULL,
 expires DATETIME(3) NOT NULL,
 locked_site VARCHAR(32) GENERATED ALWAYS AS (IF(state IN ('QUEUED','RUNNING','REVIEW'),site,NULL)) STORED,
 UNIQUE KEY fleet_mutex(locked_site),
 KEY fleet_work(state,id),
 KEY fleet_cluster(cluster_id)
) ENGINE=InnoDB;
CREATE TABLE fleet_event (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 job_id BIGINT NOT NULL,
 happened DATETIME(3) NOT NULL,
 message VARCHAR(512) NOT NULL,
 FOREIGN KEY(job_id) REFERENCES fleet_job(id)
) ENGINE=InnoDB;
