package com.starops;

import static com.starops.J.*;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Match local nodes by interface or a published Docker query port and the FE's network. No database
 * credentials are sent to an HTTP endpoint. No container lifecycle calls.
 */
final class NodeRoutes {
  private static final String DOCKER = "/usr/bin/docker";
  private static volatile List<J> cached = List.of();
  private static long checked;

  private static String run(List<String> args) throws Exception {
    List<String> cmd = new ArrayList<>(List.of(DOCKER, "--host", "unix:///var/run/docker.sock"));
    cmd.addAll(args);
    ProcessBuilder pb = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD);
    pb.environment().clear();
    Process p = pb.start();
    try (var in = p.getInputStream()) {
      FutureTask<byte[]> result = new FutureTask<>(() -> in.readNBytes(1048576));
      Thread.startVirtualThread(result);
      if (!p.waitFor(2, TimeUnit.SECONDS) || p.exitValue() != 0) return "";
      byte[] bytes = result.get(1, TimeUnit.SECONDS);
      return bytes.length >= 1048576 ? "" : new String(bytes, StandardCharsets.UTF_8).strip();
    } finally {
      if (p.isAlive()) p.destroyForcibly();
    }
  }

  static synchronized List<J> containers(boolean refresh) {
    if (!refresh && now() - checked < 60000) return cached;
    checked = now();
    cached = List.of();
    if (!Files.isExecutable(Path.of(DOCKER)) || !Files.exists(Path.of("/var/run/docker.sock")))
      return cached;
    try {
      var ids =
          run(List.of("ps", "-q", "--no-trunc"))
              .lines()
              .filter(i -> i.matches("[0-9a-f]{64}"))
              .limit(256)
              .toList();
      if (ids.isEmpty()) return cached;
      var cmd =
          new ArrayList<>(
              List.of(
                  "inspect",
                  "--type",
                  "container",
                  "--format",
                  "{{json .Config.Hostname}} {{json .NetworkSettings.Ports}} {{range"
                      + " .NetworkSettings.Networks}}{{.NetworkID}}:{{.IPAddress}} {{end}}"));
      cmd.addAll(ids);
      List<J> rows = new ArrayList<>();
      for (String line : run(cmd).lines().toList()) {
        String[] parts = line.strip().split(" +");
        if (parts.length < 3 || parts[1].equals("null")) continue;
        J item = parse("{\"host\":" + parts[0] + ",\"ports\":" + parts[1] + "}");
        J networks = j();
        for (int i = 2; i < parts.length; i++) {
          int colon = parts[i].indexOf(':');
          if (colon > 0) networks.with(parts[i].substring(0, colon), parts[i].substring(colon + 1));
        }
        rows.add(item.with("networks", networks));
      }
      cached = List.copyOf(rows);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception ignored) {
      /* Docker is optional; keep the advertised or configured routes. */
    }
    return cached;
  }

  static String localIp(String host) {
    try {
      var ips = InetAddress.getAllByName(host);
      if (ips.length != 1
          || !(ips[0] instanceof Inet4Address)
          || ips[0].isLoopbackAddress()
          || ips[0].isAnyLocalAddress()
          || NetworkInterface.getByInetAddress(ips[0]) == null) return "";
      return ips[0].getHostAddress();
    } catch (Exception ignored) {
      return "";
    }
  }

  static String published(J container, long port, String ip) {
    for (J row : container.obj("ports").list(port + "/tcp")) {
      if (in(row.s("HostIp"), "0.0.0.0", ip) && Settings.validSeed(ip + ":" + row.s("HostPort")))
        return ip + ":" + row.s("HostPort");
    }
    return "";
  }

  static boolean matches(J n, J container) {
    String host = n.s("host");
    return !host.isBlank()
        && (host.equalsIgnoreCase(container.s("host"))
            || container.obj("networks").containsValue(host));
  }

  static Map<String, String> mapped(List<J> nodes, String seed, List<J> docker) {
    String ip = seed.split(":")[0];
    Set<String> networks = new HashSet<>();
    for (J fe : nodes)
      if (fe.s("kind").equals("FE"))
        for (J row : docker)
          if (matches(fe, row) && seed.equals(published(row, fe.n("queryPort"), ip)))
            networks.addAll(row.obj("networks").keySet());
    Map<String, String> result = new HashMap<>();
    for (J node : nodes) {
      var found =
          docker.stream()
              .filter(
                  r ->
                      matches(node, r)
                          && !Collections.disjoint(networks, r.obj("networks").keySet()))
              .toList();
      if (found.size() != 1) continue;
      J container = found.getFirst();
      String route = published(container, node.n("httpPort"), ip);
      if (route.isBlank()) {
        var ips =
            container.obj("networks").entrySet().stream()
                .filter(e -> networks.contains(e.getKey()))
                .map(e -> e.getValue() + ":" + node.n("httpPort"))
                .filter(Settings::validSeed)
                .distinct()
                .toList();
        if (ips.size() == 1) route = ips.getFirst();
      }
      if (!route.isBlank()) result.put(Sources.endpoint(node), route);
    }
    return result;
  }

  static J resolve(List<J> nodes, List<String> seeds, Properties p, boolean refresh) {
    Map<String, String> mapped = new HashMap<>();
    List<J> docker = null;
    for (String seed : seeds) {
      String ip = localIp(seed.split(":")[0]);
      if (ip.isEmpty()) continue;
      if (docker == null) docker = containers(refresh);
      mapped.putAll(mapped(nodes, ip + seed.substring(seed.indexOf(':')), docker));
    }
    J routes = j();
    for (J n : nodes) {
      String key = Sources.endpoint(n), host = n.s("host"), machine = "machine." + host;
      String addr = p.getProperty(key, ""), reported = host + ":" + n.n("httpPort");
      String candidate = mapped.getOrDefault(key, "");
      boolean local = !candidate.isEmpty() || !localIp(host).isEmpty();
      if (local
          && System.getProperty("os.name", "").equals("Linux")
          && Files.isReadable(Path.of("/proc/stat"))) p.putIfAbsent(machine, "LOCAL");
      if (!candidate.isBlank()
          && !p.containsKey("override." + key)
          && addr.equalsIgnoreCase(reported)
          && p instanceof WebMonitor.Account) {
        addr = candidate;
        p.setProperty(key, addr);
      }
      routes.with(
          key,
          j(
              "address",
              addr,
              "host",
              host,
              "machine",
              p.getProperty(machine, ""),
              "docker",
              !addr.isEmpty() && addr.equals(candidate)));
    }
    return routes;
  }

  static boolean validBody(String text, String kind) {
    String prefix = "starrocks_" + kind.toLowerCase(Locale.ROOT) + "_";
    return text.lines().anyMatch(l -> l.startsWith(prefix));
  }
}
