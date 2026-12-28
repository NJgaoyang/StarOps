package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.net.http.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class VerificationTest {
  @Test
  void combineCountsNotPercentiles() {
    var a = j("complete", true, "engine_id", "a", "sample_count", 19, "bins", j("10", 19));
    var b = j("complete", true, "engine_id", "b", "sample_count", 1, "bins", j("700", 1));
    var engines = Set.of("a", "b");
    var counts = new TreeMap<Long, Long>();
    Distributions.merge(counts, Distributions.combine(List.of(a, b), engines));
    assertEquals(10, Distributions.rank(counts));
    counts.merge(700L, 1L, Long::sum);
    assertEquals(700, Distributions.rank(counts));
    assertThrows(Fault.class, () -> Distributions.combine(List.of(a), engines));
    assertThrows(Fault.class, () -> Distributions.combine(List.of(a, b, b), engines));
    assertThrows(
        Fault.class, () -> Distributions.combine(List.of(a, b.with("sample_count", 2)), engines));
    assertThrows(
        Fault.class,
        () ->
            Distributions.combine(
                List.of(a, b.with("sample_count", 1, "complete", false)), engines));
  }

  @Test
  void notificationDeliveryIsConservative() {
    HttpResponse<String> res = mock(HttpResponse.class);
    Notifications.Sender sender = req -> res;
    when(res.statusCode()).thenReturn(429);
    for (int n = 1; n <= 3; n++) assertEquals("RETRY", Notifications.send(null, n, sender));
    assertEquals("DEAD", Notifications.send(null, 4, sender));
    when(res.statusCode()).thenReturn(200);
    for (String response : List.of("", "{}", "invalid", json(j("errcode", "")))) {
      when(res.body()).thenReturn(response);
      assertEquals("UNKNOWN", Notifications.send(null, 1, sender));
    }
    when(res.body()).thenReturn(json(j("errcode", 310000)));
    assertEquals("DEAD", Notifications.send(null, 1, sender));
    when(res.body()).thenReturn(json(j("errcode", 0)));
    assertEquals("SENT", Notifications.send(null, 1, sender));
    assertEquals(
        "UNKNOWN",
        Notifications.send(
            null,
            1,
            r -> {
              throw new HttpTimeoutException("timeout");
            }));
  }

  @Test
  void observerDoesNotVote() {
    List<J> nodes =
        List.of("LEADER", "FOLLOWER", "FOLLOWER", "OBSERVER").stream()
            .map(r -> j("id", token(), "role", r, "alive", true))
            .toList();
    assertTrue(Operations.quorum(nodes, Set.of(nodes.getFirst().s("id"))));
    assertFalse(Operations.quorum(nodes, Set.of(nodes.getFirst().s("id"), nodes.get(1).s("id"))));
    assertFalse(Operations.tablet(3, "MAJORITY", 1, List.of("1", "1")));
    assertFalse(Operations.tablet(3, "ONE", 2, List.of("1")));
    assertFalse(Operations.tablet(3, "ALL", 2, List.of("1", "2")));
    assertFalse(Operations.tablet(3, "UNKNOWN", 1, List.of("1", "2", "3")));
  }

  @Test
  void fencedReceiptNeedsEveryFact() {
    var r =
        j(
            "dispatchKey",
            token(),
            "epoch",
            42,
            "issuedMs",
            now(),
            "phase",
            "STOP",
            "node",
            j("engineId", "n"));
    var ack = r.only("dispatchKey epoch").with("observedMs", now(), "engineId", "n");
    List<String> flags =
        List.of(
            "identityMatches",
            "fenced",
            "mounts",
            "stopped",
            "portsClosed",
            "pidVerified",
            "drainConfirmed",
            "noEscalation",
            "topologyPolicyPassed");
    flags.forEach(k -> ack.with(k, true));
    assertTrue(ServiceControl.verify(r, ack));
    for (String k : flags) {
      assertFalse(ServiceControl.verify(r, ack.with(k, false)));
      ack.with(k, true);
    }
    assertFalse(ServiceControl.verify(r, ack.with("observedMs", now() - 31000)));
    assertFalse(ServiceControl.verify(r, ack.with("observedMs", now(), "epoch", 41)));
  }
}
