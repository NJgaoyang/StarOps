package com.starops;

import static com.starops.J.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Local Docker only. No caller-supplied paths, commands, container names or registry pulls. */
final class ManagedDocker {
  final String name, network, label, site;
  final Properties profile;

  ManagedDocker(String site, Properties p) {
    this.site = site;
    profile = p;
    name = "sp-" + site;
    label = "starops.site=" + site;
    network = p.getProperty("network", "");
    valid(
        network.matches("172\\.(1[6-9]|2[0-9]|3[01])\\.[0-9]{1,3}")
            && Integer.parseInt(network.split("\\.")[2]) <= 255);
  }

  String run(String... args) {
    var cmd = new ArrayList<String>();
    cmd.add("/usr/bin/docker");
    cmd.addAll(List.of(args));
    try {
      var builder = new ProcessBuilder(cmd).redirectErrorStream(true);
      builder.environment().clear();
      builder.environment().put("PATH", "/usr/bin:/bin");
      var proc = builder.start();
      var output =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return new String(proc.getInputStream().readNBytes(32768), StandardCharsets.UTF_8)
                      .strip();
                } catch (Exception e) {
                  return "";
                }
              });
      try {
        check(proc.waitFor(180, TimeUnit.SECONDS), 504, "Docker 超时，需核对");
        String text = output.get(3, TimeUnit.SECONDS);
        check(proc.exitValue() == 0, 422, "Docker " + args[0] + " 未完成，请核对本机资源和镜像");
        return text;
      } finally {
        if (proc.isAlive()) proc.destroyForcibly();
      }
    } catch (Fault e) {
      throw e;
    } catch (Exception e) {
      throw fail(503, "本机 Docker 不可用");
    }
  }

  String ip(int slot) {
    return network + "." + slot;
  }

  int slot(String addr) {
    check(addr.startsWith(network + "."), 422, "节点不属于此网络");
    int i = Integer.parseInt(addr.substring(network.length() + 1));
    valid(ip(i).equals(addr) && i >= 10 && i <= 99 && i != 20);
    return i;
  }

  String role(int i) {
    return i < 20 ? "fe" : "be";
  }

  String node(int i) {
    return name + "-" + role(i) + i;
  }

  String dir(int i) {
    return i < 20 ? "/opt/starrocks/fe/meta" : "/opt/starrocks/be/storage";
  }

  String image(int i, String version) {
    String id = profile.getProperty(role(i) + "." + version, "");
    check(
        id.matches("sha256:[a-f0-9]{64}")
            && run("image", "inspect", "--format", "{{.Id}}", id).equals(id),
        422,
        "缺少已固定摘要的本地镜像");
    return id;
  }

  String volume(int i, String job) {
    return node(i) + "-v" + job;
  }

  void unused(int i, String job) {
    check(
        run("ps", "-aq", "--filter", "name=^/" + node(i) + "$").isEmpty()
            && run("volume", "ls", "-q", "--filter", "name=^" + volume(i, job) + "$").isEmpty(),
        409,
        "目标已存在，请核对");
  }

  String owned(int i, String version) {
    String fmt =
        "{{index .Config.Labels \"starops.site\"}}|{{.Image}}|{{.State.Running}}|{{(index"
            + " .NetworkSettings.Networks \""
            + name
            + "\").IPAddress}}|{{range .Mounts}}{{if eq .Destination \""
            + dir(i)
            + "\"}}{{.Name}}{{end}}{{end}}";
    String[] data = run("inspect", "--format", fmt, node(i)).split("\\|");
    check(
        data.length == 5
            && site.equals(data[0])
            && image(i, version).equals(data[1])
            && data[2].equals("true")
            && ip(i).equals(data[3])
            && data[4].matches(node(i) + "-v[0-9]+"),
        409,
        "节点归属、网络、运行状态、镜像或数据卷不一致");
    check(
        run("volume", "inspect", "--format", "{{index .Labels \"starops.site\"}}", data[4])
            .equals(site),
        409,
        "数据卷不属于此目标");
    return data[4];
  }

  void start(int i, String version, String job, boolean fresh) {
    String vol = volume(i, job);
    if (fresh) {
      unused(i, job);
      run("volume", "create", "--label", label, vol);
    }
    String script =
        i < 20
            ? "sed -i -E 's/-Xmx[0-9]+[mg]/-Xmx1536m/g' fe/conf/fe.conf && exec bash"
                + " fe/bin/start_fe.sh"
                + (i == 10 ? "" : " --helper " + ip(10) + ":9010")
            : "echo 'mem_limit = 1500M' >> be/conf/be.conf && exec bash be/bin/start_be.sh";
    run(
        "run",
        "--pull=never",
        "-d",
        "--label",
        label,
        "--env",
        "TZ=Asia/Shanghai",
        "--name",
        node(i),
        "--network",
        name,
        "--ip",
        ip(i),
        "--ulimit",
        "nofile=65535:65535",
        "--mount",
        "type=volume,src=" + vol + ",dst=" + dir(i),
        image(i, version),
        "bash",
        "-ec",
        script);
  }

  void retire(int i, String job) {
    run("stop", "--time=-1", node(i));
    run("rename", node(i), node(i) + "-before" + job);
  }

  void upgrade(List<Integer> slots, String from, String to, String job, Consumer<String> log) {
    var old = new LinkedHashMap<Integer, String>();
    for (int i : slots) old.put(i, owned(i, from));
    for (int i : slots) {
      log.accept("停机并保留 " + node(i) + " · " + old.get(i));
      retire(i, job);
    }
    for (int i : slots) {
      log.accept("离线复制 " + old.get(i) + " → " + volume(i, job));
      unused(i, job);
      run("volume", "create", "--label", label, volume(i, job));
      run(
          "run",
          "--pull=never",
          "--rm",
          "--network",
          "none",
          "--label",
          label,
          "--mount",
          "type=volume,src=" + old.get(i) + ",dst=/from,readonly",
          "--mount",
          "type=volume,src=" + volume(i, job) + ",dst=/to",
          "--entrypoint",
          "/bin/cp",
          image(i, to),
          "-a",
          "/from/.",
          "/to/");
    }
    for (int i : slots.reversed()) {
      log.accept("启动 " + node(i) + " · " + to);
      start(i, to, job, false);
    }
  }
}
