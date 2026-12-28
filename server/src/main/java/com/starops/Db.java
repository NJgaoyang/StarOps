package com.starops;

import static com.starops.J.*;

import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class Db {
  final JdbcTemplate sql;
  final TransactionTemplate tx;

  Db(JdbcTemplate sql, TransactionTemplate tx) {
    this.sql = sql;
    this.tx = tx;
    tx.setIsolationLevelName("ISOLATION_READ_COMMITTED");
  }

  <T> T atomic(Supplier<T> work) {
    return tx.execute(t -> work.get());
  }

  int run(String q, Object... a) {
    return sql.update(q, a);
  }

  List<J> rows(String q, Object... a) {
    return sql.query(
        q,
        (rs, i) -> {
          J r = j();
          var meta = rs.getMetaData();
          for (int k = 1; k <= meta.getColumnCount(); k++)
            r.with(meta.getColumnLabel(k), date(rs.getObject(k)));
          return r;
        },
        a);
  }

  J one(String q, Object... a) {
    return rows(q, a).stream().findFirst().orElse(null);
  }

  J need(String q, Object... a) {
    return found(one(q, a));
  }

  long count(String q, Object... a) {
    return sql.queryForObject(q, Long.class, a);
  }

  String id() {
    return "" + count("select last_insert_id()");
  }

  J doc(String c, String key) {
    var a = one("select body from platform_document where cluster_id=? and doc_key=?", c, key);
    return a == null ? j() : a.obj("body");
  }

  J save(String c, String key, J value) {
    run(
        "insert into platform_document values(?,?,?,now(3)) on duplicate key update"
            + " body=values(body),updated_at=now(3)",
        c,
        key,
        json(value));
    return value;
  }

  void audit(String c, J user, String req, String op, String target, String outcome, J detail) {
    run(
        "insert into"
            + " audit_record(cluster_id,actor_id,actor_name,request_id,action_code,target_key,outcome,detail_json,happened_at)"
            + " values(?,?,?,?,?,?,?,?,now(3))",
        c.isEmpty() ? null : c,
        user.get("id"),
        user.s("username", "anonymous"),
        req,
        op,
        target,
        outcome,
        json(detail));
  }
}
