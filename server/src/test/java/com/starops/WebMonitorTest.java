package com.starops;

import static com.starops.J.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WebMonitorTest {
  @TempDir Path root;

  Settings settings() {
    return new Settings(false, "", "LIVE", "", root.toString(), false, false, true);
  }

  WebMonitor monitor() {
    return new WebMonitor(null, settings(), new StarRocks3322Adapter(settings()));
  }

  @Test
  void credentialsStayBoundToCluster() throws Exception {
    Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
    J data = j("username", "reader", "password", " p@ss测试密码 ");
    J first = monitor().seal("1", data);
    assertFalse(json(first).contains(data.s("password")));
    assertNotEquals(first, monitor().seal("1", data));
    assertEquals(data, monitor().unseal("1", first));
    assertThrows(Fault.class, () -> monitor().unseal("2", first));
    Path key = root.resolve(".monitor-key");
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(key)));
    Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r-----"));
    assertThrows(Fault.class, () -> monitor().unseal("1", first));
  }

  @Test
  void upgradeRequiresTheOriginalKeyWithoutRegeneratingIt() throws Exception {
    Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
    var db = mock(Db.class);
    var vault = new WebMonitor(db, settings(), null);
    var connection = vault.seal("1", j("user", "account"));
    var robot = vault.seal("ding/2", j("access", "sample"));
    when(db.rows(anyString(), eq(WebMonitor.DOC))).thenReturn(List.of(
        j("cid", "1", "kind", WebMonitor.DOC, "body", connection),
        j("cid", "2", "kind", "ding", "body", j("robot", robot))));
    when(db.count(anyString(), eq(WebMonitor.DOC))).thenReturn(2L);
    vault.verifyStoredCredentials();
    var key = root.resolve(".monitor-key");
    var backup = Files.readAllBytes(key);
    Files.delete(key);
    assertThrows(Fault.class, vault::verifyStoredCredentials);
    assertThrows(Fault.class, () -> vault.seal("3", j()));
    assertFalse(Files.exists(key));
    Files.write(key, new byte[32]);
    Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
    assertThrows(Fault.class, vault::verifyStoredCredentials);
    Files.write(key, backup);
    vault.verifyStoredCredentials();
  }

  @Test
  void onlyUseExactConfiguredSeeds() {
    var cfg = settings();
    for (String addr :
        List.of(
            "169.254.169.254:80",
            "127.0.0.1:80",
            "0.0.0.0:80",
            "224.0.0.1:80",
            "example.org:65536",
            "100.100.100.200:80"))
      assertThrows(Fault.class, () -> WebMonitor.destination(addr, cfg, false));
    String seed = "10.1.2.3:65535";
    assertEquals(seed, WebMonitor.destination(seed, cfg, false));
    var props =
        new WebMonitor.Account(List.of(seed), j("username", "reader", "password", "dummy"), "UTC");
    assertFalse(props.toString().contains("dummy"));
    assertThrows(Fault.class, () -> monitor().sr.connect("10.1.2.3:9030", props));
  }
}
