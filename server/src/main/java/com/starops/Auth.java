package com.starops;

import static com.starops.J.*;

import jakarta.servlet.http.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.*;
import org.springframework.http.ResponseCookie;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
class Auth {
  static final String DEFAULT_ADMIN_PASSWORD = "123456";
  final Db db;
  final Settings cfg;
  final Argon2PasswordEncoder encoder = new Argon2PasswordEncoder(16, 32, 1, 19456, 2);
  final String dummy = encoder.encode(token());
  static final J perms = resource("/contracts/permissions.json");
  static final String userCols =
      "cast(u.id as char) id,u.login_name username,u.display_name"
          + " displayName,u.enabled,u.must_change mustChange,u.role_code role,u.auth_version"
          + " version";
  final Map<String, Long> challenges = new ConcurrentHashMap<>();
  final Map<String, Integer> failures = new ConcurrentHashMap<>();

  Auth(Db d, Settings s) {
    db = d;
    cfg = s;
  }

  String encodeInitial(String pass) {
    check(pass != null && !pass.isBlank() && pass.length() <= 128, 400, "初始密码不能为空且不能超过 128 位");
    return encoder.encode(pass);
  }

  String encode(String pass) {
    check(
        pass != null && pass.strip().length() >= 12 && pass.length() <= 128,
        400,
        "密码长度需为 12 到 128 位");
    return encoder.encode(pass);
  }

  String name(String value) {
    String a = value.toLowerCase(Locale.ROOT);
    valid(a.matches("[a-z0-9_.-]{2,64}"));
    return a;
  }

  boolean local(String user, String password, boolean init) {
    String u = name(user);
    boolean defaultAdmin = u.equals("admin") && DEFAULT_ADMIN_PASSWORD.equals(password);
    check(!defaultAdmin || !cfg.secure(), 400, "生产环境请设置独立管理员密码");

    String h = defaultAdmin ? encoder.encode(password) : encode(password);
    boolean mustChange = !defaultAdmin && !(init && u.equals("admin") && cfg.secure());
    db.atomic(
        () -> {
          if (init) {
            version(db.count("select count(*) from app_user") == 0);
            db.run(
                "insert into app_user"
                    + " values(1,?,'平台管理员',?,'ADMIN',1,1,?,0,null,now(3),now(3),null)",
                u,
                h,
                mustChange);
          } else {
            var r =
                db.need(
                    "select id,role_code role from app_user where login_name=? and deleted_at is"
                        + " null for update",
                    u);
            if (defaultAdmin) valid("ADMIN".equals(r.s("role")));
            reset(r.s("id"), h, !defaultAdmin);
          }
          db.audit("", j("username", "local"), token(), init ? "INIT" : "RESET", u, "OK", j());
          return null;
        });
    return mustChange;
  }

  void reset(String id, String h, boolean must) {
    db.run(
        "update app_user set"
            + " password_hash=?,must_change=?,auth_version=auth_version+1,failed_count=0,locked_until=null,updated_at=now(3)"
            + " where id=?",
        h,
        must,
        id);
    revoke(id);
  }

  void revoke(String id) {
    db.run("update auth_session set revoked_at=now(3) where user_id=? and revoked_at is null", id);
  }

  String cookie(HttpServletRequest r, String k) {
    if (r.getCookies() != null)
      for (Cookie c : r.getCookies()) if (k.equals(c.getName())) return c.getValue();
    return "";
  }

  void set(HttpServletResponse r, String name, String value, int seconds) {
    r.addHeader(
        "Set-Cookie",
        ResponseCookie.from(name, value)
            .path("/")
            .maxAge(seconds)
            .sameSite("Strict")
            .httpOnly(true)
            .secure(cfg.secure())
            .build()
            .toString());
  }

  J csrf(HttpServletResponse r) {
    String nonce = token(), csrf = token();
    long until = now() + 600000;
    challenges.entrySet().removeIf(e -> e.getValue() < now());
    check(challenges.size() < 5000, 429, "请稍后重试");
    challenges.put(hex(nonce + csrf), until);
    set(r, "STAROPS_PRE", nonce, 600);
    return j("csrfToken", csrf, "expiresAt", iso(until));
  }

  J login(HttpServletRequest req, HttpServletResponse res, J b) {
    String pre = hex(cookie(req, "STAROPS_PRE") + req.getHeader("X-CSRF-Token"));
    Long expiry = challenges.remove(pre);
    check(expiry != null && expiry > now(), 403, "登录令牌已过期");
    valid(b.s("username").length() <= 64 && b.s("password").length() <= 128);
    String name = b.s("username").toLowerCase(Locale.ROOT), src = req.getRemoteAddr();
    String bucket = "" + (now() / 300000) + "/";
    failures.keySet().removeIf(k -> !k.startsWith(bucket));
    check(
        failures.getOrDefault(bucket + src, 0) < 30
            && failures.getOrDefault(bucket + "user/" + name, 0) < 8,
        429,
        "登录过于频繁");
    J u =
        db.one(
            "select "
                + userCols
                + ",password_hash from app_user u where login_name=? and deleted_at is null for"
                + " update",
            name);
    if (!encoder.matches(b.s("password"), u == null ? dummy : u.s("password_hash"))
        || u == null
        || !u.b("enabled")) {
      failures.merge(bucket + src, 1, Integer::sum);
      failures.merge(bucket + "user/" + name, 1, Integer::sum);
      throw fail(401, "账号或密码错误");
    }
    String sid = token(), csrf = token();
    long until = now() + 28800000;
    logout(req, res);
    set(res, "STAROPS_SID", sid, 28800);
    set(res, "STAROPS_CSRF", csrf, 28800);
    db.run(
        "insert into auth_session values(?,?,?,?,now(3),now(3),?,null)",
        hash(sid),
        hash(csrf),
        u.s("id"),
        u.n("version"),
        ts(until));
    u.remove("password_hash");
    return session(u.with("expiresAt", iso(until)), csrf);
  }

  void logout(HttpServletRequest r, HttpServletResponse res) {
    db.run(
        "update auth_session set revoked_at=now(3) where token_hash=?",
        hash(cookie(r, "STAROPS_SID")));
    for (String k : List.of("STAROPS_SID", "STAROPS_CSRF", "STAROPS_PRE")) set(res, k, "", 0);
  }

  J actor(HttpServletRequest r, boolean write) {
    byte[] sid = hash(cookie(r, "STAROPS_SID"));
    J a =
        db.one(
            "select "
                + userCols
                + ",s.csrf_hash,s.expires_at expiresAt from auth_session s join app_user u on"
                + " u.id=s.user_id where token_hash=? and revoked_at is null and"
                + " s.auth_version=u.auth_version and u.enabled=1 and s.last_seen>now(3)-interval"
                + " 30 minute and expires_at>now(3)"
                + (write ? " for update" : ""),
            sid);
    check(a != null, 401, "会话已过期，请重新登录");
    if (write)
      check(
          MessageDigest.isEqual(
              (byte[]) a.get("csrf_hash"), hash(Objects.toString(r.getHeader("X-CSRF-Token"), ""))),
          403,
          "请求令牌无效");
    db.run(
        "update auth_session set last_seen=now(3) where token_hash=? and last_seen<now(3)-interval"
            + " 30 second",
        sid);
    a.remove("csrf_hash");
    return a;
  }

  J session(J a, String csrf) {
    return j(
        "user",
        a,
        "csrfToken",
        csrf,
        "expiresAt",
        a.s("expiresAt"),
        "serverTime",
        time(),
        "grants",
        a.b("mustChange")
            ? List.of()
            : db.rows("select id from sr_cluster where enabled=1").stream()
                .map(c -> grant(a, c.s("id")).with("clusterId", c.s("id")))
                .filter(g -> !g.strings("actions").isEmpty())
                .toList());
  }

  J grant(J a, String c) {
    if (a.s("role").equals("ADMIN"))
      return j(
          "actions",
          perms.get("actions"),
          "scopeMode",
          "ALL",
          "version",
          a.n("version"),
          "values",
          List.of());
    return grant(a.s("id"), c);
  }

  J grant(String id, String c) {
    J g =
        db.one(
            "select version_no version,sql_scope_mode scopeMode from user_cluster where"
                + " cluster_id=? and user_id=?",
            c,
            id);
    if (g == null)
      return j("version", 0, "scopeMode", "NONE", "actions", List.of(), "values", List.of());
    return g.with(
        "actions",
        db.sql.queryForList(
            "select action_code from action_grant where cluster_id=? and user_id=?",
            String.class,
            c,
            id),
        "values",
        db.sql.queryForList(
            "select scope_value from scope_entry where cluster_id=? and user_id=?",
            String.class,
            c,
            id));
  }

  Object users(Request x) {
    J b = x.b;
    String id = x.id, c = x.c, op = x.op;
    if (op.equals("getUsers")) {
      String term = x.p.s("q").strip().toLowerCase(Locale.ROOT);
      var users =
          db.rows(
              "select "
                  + userCols
                  + ", (select count(distinct cluster_id) from action_grant g where g.user_id=u.id)"
                  + " authorizedClusters, (select max(created_at) from auth_session a where"
                  + " a.user_id=u.id) lastLogin from app_user u where deleted_at is null order by"
                  + " u.id desc");
      return x.page(
          users.stream()
              .filter(
                  u ->
                      (u.s("username") + " " + u.s("displayName"))
                          .toLowerCase(Locale.ROOT)
                          .contains(term))
              .filter(u -> x.p.s("role").isEmpty() || u.s("role").equals(x.p.s("role")))
              .filter(
                  u ->
                      switch (x.p.s("status")) {
                        case "enabled" -> u.b("enabled");
                        case "disabled" -> !u.b("enabled");
                        case "pending" -> u.b("mustChange");
                        case "unassigned" ->
                            u.s("role").equals("USER") && u.n("authorizedClusters") == 0;
                        default -> true;
                      })
              .toList());
    }
    if (op.equals("postUsers") || op.equals("putUsersUid")) {
      valid(!b.s("displayName").isBlank() && in(b.s("role"), "USER", "ADMIN"));
      String username = name(b.s("username"));
      check(
          db.count(
                  "select count(*) from app_user where login_name=? and id<>?",
                  username,
                  op.equals("postUsers") ? "0" : id)
              == 0,
          409,
          "该登录账号已使用或已归档，请更换账号");
    }
    if (op.equals("postUsers")) {
      db.run(
          "insert into app_user values(null,?,?,?,?,?,1,1,0,null,now(3),now(3),null)",
          name(b.s("username")),
          b.s("displayName"),
          b.containsKey("initialPassword") ? encodeInitial(b.s("initialPassword")) : dummy,
          b.s("role"),
          b.b("enabled"));
      id = db.id();
    } else {
      if (x.write)
        db.rows("select id from app_user where role_code='ADMIN' order by id for update");
      J old =
          db.need(
              "select "
                  + userCols
                  + " from app_user u where id=? and deleted_at is null"
                  + (x.write ? " for update" : ""),
              id);
      if (!c.isEmpty()) {
        J prior = grant(id, c);
        if (!x.write) return prior;
        version(prior.n("version") == b.n("version"));
        check(old.s("role").equals("USER"), 422, "管理员使用内置权限");
        List<String> actions = b.strings("actions").stream().distinct().toList(),
            values =
                b.strings("values").stream()
                    .map(String::strip)
                    .filter(s -> !s.isEmpty())
                    .distinct()
                    .toList();
        valid(
            perms.strings("actions").containsAll(actions)
                && in(b.s("scopeMode"), "NONE", "DB", "ACCOUNT", "ALL"));
        for (String p : actions)
          check(actions.containsAll(perms.obj("requires").strings(p)), 422, "缺少依赖权限 " + p);
        check(
            !actions.contains("sql.clusterQuery") || b.s("scopeMode").equals("ALL"),
            422,
            "使用集群账号查询需要全部数据范围");
        if (in(b.s("scopeMode"), "ACCOUNT", "DB")) valid(!values.isEmpty());
        else values = List.of();
        if (b.containsKey("sourceClusterId"))
          version(grant(id, b.s("sourceClusterId")).n("version") == b.n("sourceVersion"));
        J after =
            j(
                "actions",
                actions,
                "scopeMode",
                b.s("scopeMode"),
                "values",
                values,
                "version",
                prior.n("version") + 1);
        J diff =
            j(
                "before",
                prior,
                "after",
                after,
                "added",
                actions.stream().filter(p -> !prior.strings("actions").contains(p)).toList(),
                "removed",
                prior.strings("actions").stream().filter(p -> !actions.contains(p)).toList(),
                "warnings",
                List.of());
        if (op.endsWith("Preview")) return diff;
        db.run("delete from user_cluster where user_id=? and cluster_id=?", id, c);
        db.run(
            "insert into user_cluster values(?,?,?,?,now(3))",
            id,
            c,
            b.s("scopeMode"),
            after.n("version"));
        for (String p : actions) db.run("insert into action_grant values(?,?,?)", id, c, p);
        for (String p : values)
          db.run("insert into scope_entry values(?,?,?,?)", id, c, b.s("scopeMode"), p);
        db.run(
            "insert into grant_change_log values(null,?,?,?,?,?,now(3),?,?)",
            c,
            id,
            x.uid(),
            prior.n("version"),
            after.n("version"),
            json(diff),
            x.req);
        db.run("update app_user set auth_version=auth_version+1 where id=?", id);
        revoke(id);
        return after;
      }
      check(!id.equals(x.uid()), 409, "请使用个人入口修改密码，不能管理当前登录账号");
      if (op.endsWith("Reset")) {
        if (b.containsKey("version")) version(b.n("version") == old.n("version"));
        boolean assigned = b.containsKey("initialPassword");
        reset(id, assigned ? encode(b.s("initialPassword")) : dummy, true);
        return x.receipt().with("state", assigned ? "PASSWORD_CHANGED" : "LOCAL_PASSWORD_REQUIRED");
      }
      boolean del = op.startsWith("delete");
      if (del && x.p.containsKey("version")) version(x.p.n("version") == old.n("version"));
      valid(!b.containsKey("initialPassword"));
      if (old.s("role").equals("ADMIN")
          && old.b("enabled")
          && (del || !b.b("enabled") || !b.s("role").equals("ADMIN")))
        check(
            db.count("select count(*) from app_user where enabled=1 and role_code='ADMIN'") > 1,
            409,
            "必须保留一个可用管理员");
      if (!del) {
        version(b.n("version") == old.n("version"));
        valid(!b.s("displayName").isBlank());
      }
      db.run(
          "update app_user set"
              + " login_name=?,display_name=?,role_code=?,enabled=?,deleted_at=?,auth_version=auth_version+1,updated_at=now(3)"
              + " where id=?",
          del ? old.s("username") : name(b.s("username")),
          del ? old.s("displayName") : b.s("displayName"),
          del ? "USER" : b.s("role"),
          !del && b.b("enabled"),
          del ? ts(now()) : null,
          id);
      revoke(id);
      if (del || !old.s("role").equals(b.s("role"))) {
        db.run("delete from user_cluster where user_id=?", id);
      }
      if (del) return x.receipt();
    }
    return db.need("select " + userCols + " from app_user u where id=?", id);
  }
}
