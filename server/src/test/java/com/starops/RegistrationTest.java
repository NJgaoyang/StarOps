package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class RegistrationTest {
  final Settings settings =
      new Settings(
          false, "", "LIVE", "fe.example:9030, 192.168.1.8,fe2.example", "", false, false, true);
  final Cluster cluster = new Cluster(null, settings, null);

  J body(String seed) {
    return j(
        "clusterKey",
        "test",
        "name",
        "测试",
        "timezone",
        "UTC",
        "seedAddresses",
        List.of(seed),
        "policy",
        j("opsEnabled", false));
  }

  @Test
  void allowHostRegardlessOfPort() {
    for (String host : List.of("fe.example", "FE.EXAMPLE", "fe2.example", "192.168.1.8")) {
      for (int port : List.of(1, 9030, 9031, 13306, 65535)) {
        assertTrue(settings.allowed(host + ":" + port));
        cluster.validate(body(host + ":" + port));
      }
    }
    assertFalse(settings.allowed("other.fe.example:9030"));
    assertFalse(settings.allowed("fe.example.invalid:9031"));
    assertFalse(settings.allowed("192.168.1.80:9031"));
  }

  @Test
  void onlyRegisterCanUseUnapprovedHosts() {
    J data = body("not-listed.example:9031");
    assertEquals(422, assertThrows(Fault.class, () -> cluster.validate(data)).code);
    cluster.validate(data.with("registerOnly", true));
    assertThrows(Fault.class, () -> cluster.validate(data.copy().with("monitorAlias", "a")));
    assertThrows(
        Fault.class, () -> cluster.validate(data.copy().with("policy", j("opsEnabled", true))));
    var seeds = List.of("fe.example:9031", "other.example:9030", "other.example:65535");
    assertEquals(List.of("other.example"), settings.pendingHosts(seeds));
    assertThrows(Fault.class, () -> settings.requireApproved(seeds));
  }

  @Test
  void rejectMalformedEndpointsBeforeSaving() {
    for (String seed :
        List.of(
            "example",
            "foo:",
            "fe.example:65536",
            "fe.example:0",
            "fe.example:-1",
            "a:1:3",
            "https://a:1",
            "user@fe.example:123",
            "127.0.0.999:3306",
            "fe..example:1",
            "fe.example:3306/path")) {
      assertFalse(settings.allowed(seed));
      assertThrows(
          Fault.class, () -> cluster.validate(body(seed).with("registerOnly", true)), seed);
    }
  }
}
