-- Only infer exact, distinctive collector projections for pre-marker data.
ALTER TABLE query_exec ADD COLUMN sql_class VARCHAR(12) NOT NULL DEFAULT 'BUSINESS';
UPDATE query_exec SET sql_class='INFERRED' WHERE sql_masked IN (
 'select job_id,label,database_name,state,type,sink_rows,create_time,load_finish_time from information_schema.loads order by create_time desc limit ?',
 'select id as job_id,db_name as database_name,table_name,label,state,type,sink_rows,create_time,load_finish_time,progress from information_schema.loads order by create_time desc limit ?',
 'select id,txn_id,db_name,table_name,label,type,state,num_rows_normal,num_load_bytes,create_time_ms,end_time_ms from information_schema.stream_loads order by id desc limit ?',
 'select materialized_view_id,table_schema,table_name,refresh_type,last_refresh_start_time,last_refresh_duration,last_refresh_state,materialized_view_definition from information_schema.materialized_views limit ?',
 'select table_schema,table_name,data_length from information_schema.tables where table_type=? and table_schema not in (?,?,?) order by data_length desc limit ?'
);
CREATE INDEX ix_query_class ON query_exec(cluster_id,sql_class,started_at,id);
CREATE INDEX ix_query_cleanup ON query_exec(cluster_id,last_seen,id);
