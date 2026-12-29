package com.starops;

import static com.starops.J.*;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.stream.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class Notifications {
  @org.springframework.beans.factory.annotation.Autowired WebMonitor vault;
  final Db db;
  final Settings cfg;

  Notifications(Db d, Settings s) {
    db = d;
    cfg = s;
  }

  static final List<String> TOPICS = List.of("NODE", "RESOURCE");

  J config(String c) {
    J v = db.doc(c, "ding");
    if (!v.isEmpty()) {
      var topics = v.strings("topics").stream().filter(TOPICS::contains).toList();
      if (topics.isEmpty()) v.with("enabled", false);
      return v.with(
          "topics", topics, "slowThresholdMs", null, "mentionPolicy", "NONE", "mergeSec", 0);
    }
    return j(
        "version",
        0,
        "name",
        "运维通知",
        "enabled",
        false,
        "provider",
        "WEBHOOK",
        "authMode",
        "NONE",
        "secretConfigured",
        false,
        "topics",
        TOPICS,
        "levels",
        List.of("WARNING", "CRITICAL", "RECOVERY"),
        "mentionPolicy",
        "NONE",
        "mergeSec",
        0);
  }

  static final String select =
      "select id,state_code state,source_type topic,source_key sourceId,attempts,created_at"
          + " createdAt,sent_at sentAt,last_error reason,payload_masked->>'$.text' preview from"
          + " notify_outbox where cluster_id=?";

  static String topicName(String topic) {
    return switch (topic) {
      case "NODE" -> "节点状态";
      case "RESOURCE" -> "资源使用";
      default -> "运维事件";
    };
  }

  // Each open gap has a durable identity, including gaps carried across a restart.
  void collector(String c, String key, String target, boolean recovered) {
    J gap =
        db.one(
            """
            select g.id, s.failure_count failures, s.last_error code, cl.display_name name
            from collector_gap g join collector_state s using(cluster_id,collector_key,target_key)
            join sr_cluster cl on cl.id=g.cluster_id
            where g.cluster_id=? and g.collector_key=? and g.target_key=?
            and (g.ended_at is null)=? order by g.id desc limit 1
            """,
            c,
            key,
            target,
            !recovered);
    if (gap == null || !recovered && gap.n("failures") < 3) return;
    String source = "collector-" + gap.s("id");
    J previous =
        db.one(
            "select state_code state from notify_outbox where cluster_id=? and dedup_key=?",
            c,
            hash(source));
    if (recovered
        ? previous == null || !in(previous.s("state"), "SENT", "SENDING", "PENDING", "RETRY")
        : previous != null) return;
    String description =
        recovered
            ? "采集已恢复"
            : "采集连续失败 "
                + gap.n("failures")
                + " 次 · "
                + Metrics.failureReason(gap.s("code"))
                + " ("
                + gap.s("code")
                + ")";
    String text =
        gap.s("name")
            + " · "
            + (key.equals("audit") ? "SQL 审计" : key)
            + " · 目标 "
            + target
            + " · "
            + description;
    db.atomic(
        () ->
            enqueue(
                c,
                "NODE",
                recovered ? source + "-recovered" : source,
                recovered ? "RECOVERY" : "CRITICAL",
                text,
                false));
  }

  String enqueue(
      String c, String topic, String source, String severity, String text, boolean test) {
    valid(TOPICS.contains(topic));
    J v = config(c);
    boolean enabled =
        v.b("enabled")
            && v.b("secretConfigured")
            && cfg.notifications()
            && !cfg.mock()
            && (test
                || v.strings("topics").contains(topic) && v.strings("levels").contains(severity));
    J silence = db.doc(c, "silence");
    boolean muted = !test && silence.n("from") <= now() && now() < silence.n("to");
    enabled &= !muted;
    // Identical text on separate events must still produce separate messages.
    String bucket = muted ? "silent:" + source : source;
    String state = enabled ? "PENDING" : "SKIPPED";
    String reason =
        enabled
            ? null
            : muted
                ? "维护期通知静默"
                : cfg.mock()
                    ? "模拟环境不投递"
                    : !cfg.notifications()
                        ? "平台外发开关已关闭"
                        : !v.b("enabled")
                            ? "渠道已禁用"
                            : !v.b("secretConfigured")
                                ? "未配置机器人 Webhook"
                                : !v.strings("topics").contains(topic) ? "未订阅该主题" : "未订阅该级别";
    db.run(
        """
insert into notify_outbox(cluster_id,dedup_key,source_type,source_key,payload_masked,state_code,attempts,next_due,epoch_no,last_error,created_at)
values(?,?,?,?,?,?,0,?,0,?,now(3)) on duplicate key update id=last_insert_id(id)
""",
        c,
        source.startsWith("collector-")
            ? hash(source)
            : hash(v.n("version") + ":" + topic + ":" + bucket),
        topic,
        source,
        json(
            j(
                "text",
                safe(text),
                "severity",
                severity,
                "version",
                v.n("version"),
                "test",
                test,
                "count",
                1)),
        state,
        ts(now()),
        reason);
    return db.id();
  }

  static final String WEBHOOK = "https://oapi.dingtalk.com/robot/send?access_token=";

  static String access(String url) {
    check(
        url.startsWith(WEBHOOK)
            && url.substring(WEBHOOK.length()).matches("[a-zA-Z0-9_.=-]{1,2048}"),
        422,
        "请粘贴完整的钉钉机器人 Webhook，地址应以 " + WEBHOOK + " 开头");
    return url.substring(WEBHOOK.length());
  }

  J view(J v) {
    return v.copy()
        .with(
            "robot",
            null,
            "secretId",
            null,
            "keyword",
            null,
            "keywordMasked",
            v.s("keyword").isBlank() ? null : "已设置",
            "webhookConfigured",
            v.containsKey("robot"),
            "outboundEnabled",
            cfg.notifications() && !cfg.mock() && !cfg.cli());
  }

  J save(String c, J b, J v) {
    version(v.n("version") == b.n("version"));
    String mode = b.s("authMode");
    String url = b.s("webhook").strip(), sign = b.s("signSecret").strip();
    boolean signing = mode.equals("SIGNED"), direct = v.containsKey("robot") || !url.isEmpty();
    boolean clear = b.b("clearWebhook");
    check(!b.s("name").isBlank(), 422, "请输入机器人名称");
    check(
        !b.b("enabled") || (!b.strings("topics").isEmpty() && !b.strings("levels").isEmpty()),
        422,
        "至少选择一种通知主题和一个通知级别");
    valid(TOPICS.containsAll(b.strings("topics")));
    J next =
        b.only("enabled name topics levels provider authMode")
            .with("version", v.n("version") + 1, "mentionPolicy", "NONE", "mergeSec", 0);
    if (clear) {
      valid(!b.b("enabled") && url.isEmpty() && sign.isEmpty());
      next.with("provider", "WEBHOOK", "authMode", "NONE", "secretConfigured", false);
    } else if (direct) {
      valid(
          b.s("provider").equals("WEBHOOK")
              && !mode.equals("ENTERPRISE")
              && b.s("secretId").isEmpty());
      J saved =
          url.isEmpty() ? vault.unseal("ding/" + c, v.obj("robot")) : j("access", access(url));
      if (signing) {
        if (!sign.isEmpty()) saved.with("secret", sign);
        check(!saved.s("secret").isBlank(), 422, "加签模式需要填写机器人的加签密钥");
      } else saved.remove("secret");
      next.with("robot", vault.seal("ding/" + c, saved), "secretConfigured", true);
    } else {
      // Keep file-based channels readable until an administrator replaces them.
      String id = b.s("secretId", v.s("secretId"));
      if (!id.isEmpty())
        db.need(
            "select id from secret_binding where id=? and cluster_id=? and purpose='DING' and"
                + " enabled=1",
            id,
            c);
      valid(sign.isEmpty() && b.s("provider").equals("ENTERPRISE") == mode.equals("ENTERPRISE"));
      check(!b.b("enabled") || !id.isEmpty(), 422, "请填写钉钉机器人 Webhook");
      next.with("secretId", id, "secretConfigured", !id.isEmpty());
    }
    if (!clear && mode.equals("KEYWORD")) {
      String keyword = b.s("keyword").strip();
      if (keyword.isEmpty() && url.isEmpty()) keyword = v.s("keyword");
      check(!keyword.isEmpty(), 422, "请填写机器人设置的关键词");
      next.with("keyword", keyword);
    }
    return view(db.save(c, "ding", next));
  }

  Properties robot(String c, J v) {
    if (v.containsKey("robot")) {
      J data = vault.unseal("ding/" + c, v.obj("robot"));
      Properties p = new Properties();
      p.setProperty("access", data.s("access"));
      p.setProperty("secret", data.s("secret"));
      p.setProperty("allowTest", "true");
      return p;
    }
    return cfg.secret(
        db.need(
                "select provider_ref ref from secret_binding where id=? and cluster_id=? and"
                    + " purpose='DING' and enabled=1",
                v.s("secretId"),
                c)
            .s("ref"));
  }

  Object handle(Request x, String op) {
    String c = x.c;
    J b = x.b, v = config(c);
    String topic = b.s("sampleTopic");
    if (op.equals("getDingtalk")) return view(v);
    if (op.equals("getDeliveries"))
      return x.page(
          db.rows(select + " order by id desc", c).stream()
              .filter(r -> x.eq(r, "topic", "sourceId"))
              .toList());
    db.need("select id from sr_cluster where id=? for update", c);
    v = config(c);
    if (op.equals("putDingtalk")) return save(c, b, v);
    version(v.n("version") == b.n("channelVersion") && v.n("version") > 0);
    valid(v.strings("topics").contains(topic));
    String id =
        enqueue(c, topic, x.req, "WARNING", "StarOps · " + topicName(topic) + " 测试通知", true);
    return db.need(select + " and id=?", c, id);
  }

  static HttpRequest buildRequest(String c, String outbox, J v, J payload, Properties p)
      throws Exception {
    if (payload.b("test")) valid(Boolean.parseBoolean(p.getProperty("allowTest")));
    if (payload.n("count") > 1)
      payload.with("text", payload.s("text") + " · 同类事件 " + payload.n("count") + " 次");
    boolean enterprise = v.s("provider").equals("ENTERPRISE");
    String access = p.getProperty("access");
    valid(access.matches("[a-zA-Z0-9_.=-]{1,2048}"));
    String url = WEBHOOK + access;
    if (v.s("authMode").equals("SIGNED")) {
      long stamp = now();
      String secret = p.getProperty("secret");
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      url +=
          "&timestamp="
              + stamp
              + "&sign="
              + URLEncoder.encode(
                  Base64.getEncoder()
                      .encodeToString(
                          mac.doFinal((stamp + "\n" + secret).getBytes(StandardCharsets.UTF_8))),
                  StandardCharsets.UTF_8);
    }
    String body =
        json(
            j(
                "msgtype",
                "text",
                "text",
                j("content", v.s("keyword", "StarOps") + " " + payload.s("text")),
                "at",
                j("isAtAll", false)));
    var builder = HttpRequest.newBuilder();
    if (enterprise) {
      URI gateway = URI.create(p.getProperty("gateway"));
      valid(
          "https".equals(gateway.getScheme())
              && gateway.getHost() != null
              && gateway.getRawUserInfo() == null
              && gateway.getQuery() == null
              && gateway.getFragment() == null);
      String conversation = p.getProperty("conversation", "");
      valid(!conversation.isBlank());
      // The site gateway owns tenant-specific token refresh and robot capability negotiation.
      builder
          .header("Authorization", "Bearer " + access)
          .header("Idempotency-Key", c + "-" + outbox);
      url = gateway.toString();
      body =
          json(j("conversation", conversation, "content", payload.s("text"), "mentionAll", false));
    }
    return builder
        .uri(URI.create(url))
        .timeout(Duration.ofSeconds(5))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();
  }

  interface Sender {
    HttpResponse<String> transmit(HttpRequest req) throws Exception;
  }

  static String send(HttpRequest req, long attempt, Sender sender) {
    try {
      var res = sender.transmit(req);
      if (res.statusCode() == 429) return attempt <= 3 ? "RETRY" : "DEAD";
      if (res.statusCode() >= 400 && res.statusCode() < 500 && res.statusCode() != 408)
        return "DEAD";
      if (res.statusCode() != 200) return "UNKNOWN";
      J body = parse(res.body());
      if (!body.s("errcode").matches("-?[0-9]+")) return "UNKNOWN";
      return body.n("errcode") == 0 ? "SENT" : "DEAD";
    } catch (Exception e) {
      return "UNKNOWN";
    }
  }

  // Wake the outbox only after the incident transaction commits. Scheduled delivery also handles
  // retries.
  @org.springframework.transaction.event.TransactionalEventListener(fallbackExecution = true)
  void wake(AlertChange change) {
    if (change.outbox() != null && cfg.notifications() && !cfg.mock() && !cfg.cli())
      Thread.startVirtualThread(() -> deliver(change.outbox()));
  }

  @Scheduled(fixedDelay = 5000)
  void deliver() {
    if (cfg.cli() || !cfg.notifications() || cfg.mock()) return;
    db.run(
        "update notify_outbox set state_code='UNKNOWN',last_error='响应未核实' where"
            + " state_code='SENDING' and lease_until<now(3)");
    deliver(null);
  }

  void deliver(String outbox) {
    J row =
        db.atomic(
            () -> {
              J r =
                  db.one(
                      "select id,cluster_id c,source_type topic,payload_masked payload,attempts"
                          + " from notify_outbox where state_code in ('PENDING','RETRY') and"
                          + " next_due<=now(3) and cluster_id in (select id from sr_cluster where"
                          + " enabled=1) and (? is null or id=?) order by id limit 1 for update"
                          + " skip locked",
                      outbox,
                      outbox);
              if (r == null) return null;
              if (!TOPICS.contains(r.s("topic"))) {
                db.run(
                    "update notify_outbox set state_code='SKIPPED',last_error='通知主题已停用' where id=?",
                    r.s("id"));
                return null;
              }
              db.run(
                  "update notify_outbox set state_code='SENDING',lease_until=now(3)+interval 1"
                      + " minute,attempts=attempts+1 where id=?",
                  r.s("id"));
              return r;
            });
    if (row == null) return;
    String c = row.s("c");
    J payload = row.obj("payload"), v = config(c);
    String result = "DEAD";
    long attempt = row.n("attempts") + 1;
    try {
      if (!v.b("enabled") || v.n("version") != payload.n("version")) result = "SKIPPED";
      else {
        var p = robot(c, v);
        HttpRequest request = buildRequest(c, row.s("id"), v, payload, p);
        result =
            send(
                request,
                attempt,
                req ->
                    HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build()
                        .send(req, HttpResponse.BodyHandlers.ofString()));
      }
    } catch (Exception ignored) {
    }
    String state = result;
    db.atomic(
        () -> {
          int n =
              db.run(
                  "update notify_outbox set"
                      + " state_code=?,next_due=?,sent_at=if(?='SENT',now(3),null),last_error=?"
                      + " where id=? and state_code='SENDING'",
                  state,
                  ts(
                      now()
                          + (attempt == 1 ? 60 : attempt == 2 ? 300 : 900) * 1000
                          + RNG.nextInt(5000)),
                  state,
                  state.equals("SENT") ? null : state,
                  row.s("id"));
          if (n == 1)
            db.audit(
                c,
                j("username", "outbox"),
                token(),
                "NOTIFY",
                row.s("id"),
                state,
                j("attempt", attempt));
          if (n == 1)
            db.run(
                "insert into delivery_attempt values(null,?,?,?,?,null,null,now(3),now(3),1)",
                c,
                row.s("id"),
                attempt,
                state);
          return null;
        });
  }
}
