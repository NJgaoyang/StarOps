package com.starops;

import static com.starops.J.*;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.stream.*;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.*;
import org.springframework.boot.context.properties.*;
import org.springframework.scheduling.annotation.*;
import org.springframework.web.bind.annotation.*;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(Settings.class)
public class StarOps {
  @org.springframework.context.annotation.Bean
  org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy migrationStrategy() {
    return f -> {
      if (Boolean.getBoolean("validateOnly")) f.validate();
      else f.migrate();
    };
  }

  public static void main(String[] args) throws Exception {
    TimeZone.setDefault(TimeZone.getTimeZone(BEIJING));
    if (args.length > 0 && args[0].equals("doctor")) {
      Doctor.verify(args.length > 1 ? args[1] : "check");
      return;
    }
    SpringApplication app = new SpringApplication(StarOps.class);
    boolean cli =
        args.length > 0
            && in(args[0], "init-admin", "password", "validate", "migrate", "import-window");
    if (cli) {
      System.setProperty("validateOnly", String.valueOf(in(args[0], "validate", "import-window")));
      app.setWebApplicationType(WebApplicationType.NONE);
      // A read-only preflight on the old schema may see a pending time migration.
      if (args[0].equals("validate"))
        System.setProperty("spring.flyway.ignore-migration-patterns", "*:pending");
      System.setProperty("starops.cli", "true");
    }
    var ctx = app.run(args);
    if (cli)
      try (ctx) {
        var fly = ctx.getBean(org.flywaydb.core.Flyway.class);
        fly.validate();
        if (args[0].equals("validate")) ctx.getBean(WebMonitor.class).verifyStoredCredentials();
        if (args[0].equals("import-window")) {
          valid(args.length == 2);
          Maintenance.apply(ctx.getBean(Db.class), ctx.getBean(Settings.class), args[1]);
          System.out.println("已导入并审计维护窗口");
        }
        if (in(args[0], "init-admin", "password")) {
          String name = args.length > 1 ? args[1] : "admin";
          boolean init = args[0].equals("init-admin");
          String pass =
              init && !ctx.getBean(Settings.class).secure() && "admin".equalsIgnoreCase(name)
                  ? Auth.DEFAULT_ADMIN_PASSWORD
                  : System.console() != null
                      ? new String(System.console().readPassword("输入新密码（至少 12 位） "))
                      : new BufferedReader(new InputStreamReader(System.in)).readLine();
          boolean mustChange = ctx.getBean(Auth.class).local(name, pass, init);
          System.out.println(mustChange ? "已设置一次性密码，首次登录需改密" : "管理员密码已设置，可直接登录");
        }
      }
  }
}

@ConfigurationProperties(prefix = "starops", ignoreUnknownFields = false)
record Settings(
    boolean secure,
    String origin,
    String mode,
    String hosts,
    String secretDir,
    boolean notifications,
    boolean execution,
    boolean cli) {
  Settings {
    valid(in(mode, "LIVE", "MOCK"));
  }

  boolean mock() {
    return mode.equals("MOCK");
  }

  static boolean validSeed(String seed) {
    if (seed == null || seed.length() > 259) return false;
    int colon = seed.indexOf(':');
    if (colon < 1 || colon > 253) return false;
    String port = seed.substring(colon + 1);
    if (!port.matches("[1-9][0-9]{0,4}") || Integer.parseInt(port) > 65535) return false;
    String host = seed.substring(0, colon);
    String[] labels = host.split("\\.", -1);
    for (String label : labels)
      if (!label.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")) return false;
    if (host.matches("[0-9.]+")) {
      if (labels.length != 4) return false;
      for (String octet : labels)
        if (!octet.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(octet) > 255) return false;
    }
    return true;
  }

  boolean allowed(String seed) {
    if (!validSeed(seed)) return false;
    String host = seed.substring(0, seed.indexOf(':'));
    // Older installations list host:port. Approval follows the hostname, never the port.
    for (String entry : hosts.split(",")) {
      String value = entry.trim();
      if (value.contains(":")) {
        if (!validSeed(value)) continue;
        value = value.substring(0, value.indexOf(':'));
      }
      if (host.equalsIgnoreCase(value)) return true;
    }
    return false;
  }

  List<String> pendingHosts(List<String> seeds) {
    if (mock()) return List.of();
    return seeds.stream().filter(s -> !allowed(s)).map(s -> s.split(":", 2)[0]).distinct().toList();
  }

  void requireApproved(List<String> seeds) {
    var blocked = pendingHosts(seeds);
    if (!blocked.isEmpty()) throw fail(422, "已有文件凭据未获授权访问 " + blocked.getFirst() + "，请改用账号密码连接。");
  }

  Properties secret(String key) {
    valid(key.matches("[A-Za-z0-9_-]{1,64}"));
    Path base = Path.of(secretDir), f = base.resolve(key);
    try {
      check(
          !Files.isSymbolicLink(f)
              && Files.isRegularFile(f)
              && ((int) Files.getAttribute(f, "unix:mode") & 077) == 0
              && ((int) Files.getAttribute(base, "unix:mode") & 077) == 0,
          422,
          "请核对密钥权限");
      Properties p = new Properties();
      try (var stream = Files.newInputStream(f)) {
        p.load(stream);
      }
      return p;
    } catch (IOException e) {
      throw fail(422, "服务端凭据不存在或不可读");
    }
  }
}

@RestController
class Health {
  final Db db;
  final PollScheduler scheduler;

  Health(Db d, PollScheduler s) {
    db = d;
    scheduler = s;
  }

  @GetMapping("/health")
  org.springframework.http.ResponseEntity<?> health() {
    try {
      if (!scheduler.ready)
        return org.springframework.http.ResponseEntity.status(503).body(j("ready", false));
      db.count("select 1");
      return org.springframework.http.ResponseEntity.ok(j("ready", true));
    } catch (Exception e) {
      return org.springframework.http.ResponseEntity.status(503).body(j("ready", false));
    }
  }
}
