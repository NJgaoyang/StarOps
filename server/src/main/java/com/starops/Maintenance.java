package com.starops;

import static com.starops.J.*;

import java.util.*;

/** Import a site-controlled, monotonically versioned approval. No HTTP write route. */
final class Maintenance {
  static void apply(Db db, Settings cfg, String alias) {
    valid(alias.matches("window_[a-zA-Z0-9_-]{1,50}"));
    Properties p = cfg.secret(alias);
    J x = j();
    p.forEach((k, v) -> x.with(k, v));
    var c = x.s("cluster");
    var user = x.s("actor");
    var ref = x.s("reference");
    var state = x.s("state");
    var actions = List.of(x.s("actions").split(","));
    valid(
        c.matches("[1-9][0-9]{0,17}")
            && user.matches("[1-9][0-9]{0,17}")
            && ref.matches("[a-zA-Z0-9_.-]{1,100}")
            && x.s("approvedBy").matches("[a-zA-Z0-9_.@-]{1,80}"));
    valid(
        in(state, "APPROVED", "REVOKED")
            && x.n("revision") > 0
            && actions.stream().allMatch(a -> in(a, "STOP", "RESTART")));
    long start = ms(x.s("begin")), end = ms(x.s("end"));
    valid(start < end && (state.equals("REVOKED") || end > now()));
    db.atomic(
        () -> {
          db.need("select id from sr_cluster where id=? for update", c);
          db.need("select id from app_user where id=?", user);
          J old =
              db.one(
                  "select id,revision_no rev from maintenance_window where cluster_id=? and"
                      + " external_ref=? for update",
                  c,
                  ref);
          if (old == null)
            db.run(
                "insert into maintenance_window values(null,?,?,?,?,?,?,?,?,?,now(3))",
                c,
                ref,
                user,
                json(j("actions", actions)),
                ts(start),
                ts(end),
                state,
                x.s("approvedBy"),
                x.n("revision"));
          else {
            valid(old.n("rev") < x.n("revision"));
            db.run(
                "update maintenance_window set"
                    + " actor_id=?,allowed_json=?,begins_at=?,expires_at=?,approval_state=?,approved_by=?,revision_no=?,updated_at=now(3)"
                    + " where id=?",
                user,
                json(j("actions", actions)),
                ts(start),
                ts(end),
                state,
                x.s("approvedBy"),
                x.n("revision"),
                old.s("id"));
          }
          db.audit(
              c,
              j("username", x.s("approvedBy")),
              UUID.randomUUID().toString(),
              "MAINTENANCE_WINDOW",
              ref,
              state,
              x.only("actor actions revision begin end"));
          return null;
        });
  }
}
