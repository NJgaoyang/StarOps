package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

class RobotDeliveryTest {
  static J body(HttpRequest request) throws Exception {
    var result = new CompletableFuture<J>();
    request
        .bodyPublisher()
        .orElseThrow()
        .subscribe(
            new Flow.Subscriber<ByteBuffer>() {
              final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

              public void onSubscribe(Flow.Subscription sub) {
                sub.request(Long.MAX_VALUE);
              }

              public void onNext(ByteBuffer b) {
                byte[] part = new byte[b.remaining()];
                b.get(part);
                bytes.writeBytes(part);
              }

              public void onError(Throwable t) {
                result.completeExceptionally(t);
              }

              public void onComplete() {
                result.complete(parse(bytes.toString(StandardCharsets.UTF_8)));
              }
            });
    return result.get(2, TimeUnit.SECONDS);
  }

  @Test
  void noMentionEvenWithLegacySettings() throws Exception {
    Properties p = new Properties();
    p.setProperty("access", "test");
    p.setProperty("gateway", "https://example.invalid/robot");
    p.setProperty("conversation", "example");
    p.setProperty("allowTest", "true");
    for (String policy : List.of("NONE", "SEVERE", "ALWAYS"))
      for (String level : List.of("WARNING", "CRITICAL", "RECOVERY"))
        for (boolean test : List.of(true, false)) {
          J config = j("mentionPolicy", policy, "provider", "WEBHOOK");
          J message = j("text", "通知", "severity", level, "test", test);
          var direct = body(Notifications.buildRequest("1", "1", config, message, p));
          assertEquals(false, direct.obj("at").get("isAtAll"));
          assertEquals("StarOps 通知", direct.obj("text").s("content"));
          var enterprise =
              body(
                  Notifications.buildRequest(
                      "1", "1", config.with("provider", "ENTERPRISE"), message, p));
          assertEquals(false, enterprise.get("mentionAll"));
        }
  }

  @Test
  void legacyTopicsAreNotReplacedWithNewSubscriptions() {
    Db db = mock(Db.class);
    var service = new Notifications(db, null);
    when(db.doc("1", "ding"))
        .thenReturn(
            j(),
            j(
                "enabled",
                true,
                "topics",
                List.of("LOAD", "RESOURCE", "SLOW_SQL"),
                "slowThresholdMs",
                5000),
            j("enabled", true, "topics", List.of("OP_RESULT", "MV")));
    assertEquals(List.of("NODE", "RESOURCE"), service.config("1").strings("topics"));
    J mixed = service.config("1");
    assertEquals(List.of("RESOURCE"), mixed.strings("topics"));
    assertTrue(mixed.b("enabled"));
    assertFalse(mixed.containsKey("slowThresholdMs"));
    J retired = service.config("1");
    assertFalse(retired.b("enabled"));
    assertTrue(retired.strings("topics").isEmpty());
    for (String topic : List.of("SLOW_SQL", "MV", "LOAD", "OP_RESULT"))
      assertThrows(Fault.class, () -> service.enqueue("1", topic, "1", "WARNING", "test", true));
  }

  @Test
  void retiredOutboxEntriesNeverReachTheSender() {
    Db db = mock(Db.class);
    var service = new Notifications(db, null);
    when(db.atomic(any()))
        .thenAnswer(
            invocation -> ((java.util.function.Supplier<?>) invocation.getArgument(0)).get());
    for (String topic : List.of("SLOW_SQL", "LOAD", "MV", "OP_RESULT")) {
      when(db.one(startsWith("select id,cluster_id"), eq(topic), eq(topic)))
          .thenReturn(j("id", topic, "topic", topic));
      service.deliver(topic);
      verify(db).run(contains("state_code='SKIPPED'"), eq(topic));
    }
    verify(db, never()).run(contains("state_code='SENDING'"), any(Object[].class));
  }

  @Test
  void oneNotificationPerEvent() {
    Db db = mock(Db.class);
    Settings cfg = new Settings(false, "", "LIVE", "", "", true, false, true);
    Notifications service = new Notifications(db, cfg);
    J old =
        j(
            "enabled",
            true,
            "mentionPolicy",
            "ALWAYS",
            "mergeSec",
            3600,
            "secretConfigured",
            true,
            "topics",
            List.of("NODE"),
            "levels",
            List.of("WARNING"));
    when(db.doc("1", "ding")).thenAnswer(i -> old.copy());
    when(db.doc("1", "silence")).thenReturn(j());
    J current = service.config("1");
    assertEquals("NONE", current.s("mentionPolicy"));
    assertEquals(0, current.n("mergeSec"));
    var inserts = new java.util.ArrayList<Object[]>();
    when(db.run(startsWith("insert into notify_outbox"), any(Object[].class)))
        .thenAnswer(
            i -> {
              inserts.add(i.getArguments());
              return 1;
            });
    long from = now();
    for (String event : List.of("n1", "n2"))
      service.enqueue("1", "NODE", event, "WARNING", "节点离线", false);
    assertEquals(2, inserts.size());
    assertFalse(java.util.Arrays.equals((byte[]) inserts.get(0)[2], (byte[]) inserts.get(1)[2]));
    for (var args : inserts) {
      assertEquals("PENDING", args[6]);
      long due = ((java.sql.Timestamp) args[7]).getTime();
      assertTrue(due >= from && due <= now());
    }
  }
}
