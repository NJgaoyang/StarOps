package com.starops;

import static com.starops.J.*;

import com.jcraft.jsch.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

final class SshMetrics {
  private static final String COMMAND =
      "cat /proc/sys/kernel/random/boot_id /proc/stat /proc/meminfo";

  static Session session(Settings cfg, J row, boolean probe) throws Exception {
    String address = WebMonitor.destination(row.s("address"), cfg, false);
    String[] parts = address.split(":");
    JSch ssh = new JSch();
    if (!probe && row.s("mode").equals("KEY"))
      ssh.addIdentity("monitor", row.s("secret").getBytes(StandardCharsets.UTF_8), null, null);
    Session s =
        ssh.getSession(probe ? "monitor" : row.s("user"), parts[0], Integer.parseInt(parts[1]));
    s.setTimeout(4500);
    s.setConfig("PreferredAuthentications", row.s("mode").equals("KEY") ? "publickey" : "password");
    if (!probe && row.s("mode").equals("PASSWORD")) s.setPassword(row.s("secret"));
    return s;
  }

  // Abort key exchange before authentication. Trust is established separately by the operator.
  static String fingerprint(Settings cfg, J row) {
    AtomicReference<String> observed = new AtomicReference<>();
    try {
      Session s = session(cfg, row, true);
      try {
        Hosts.verifyHost(s, "", observed::set);
        s.connect(4000);
      } finally {
        s.disconnect();
      }
    } catch (Exception ignored) {
    }
    check(observed.get() != null, 422, "无法读取 SSH 指纹，请核对主机、端口和网络");
    return observed.get();
  }

  static J sample(Settings cfg, J row) throws Exception {
    AtomicReference<String> observed = new AtomicReference<>();
    Session s = session(cfg, row, false);
    try {
      Hosts.verifyHost(s, row.s("fingerprint"), observed::set);
      s.connect(4500);
      ChannelExec exec = (ChannelExec) s.openChannel("exec");
      exec.setCommand(COMMAND);
      exec.setInputStream(null);
      try (InputStream in = exec.getInputStream()) {
        exec.connect(3000);
        FutureTask<byte[]> read = new FutureTask<>(() -> in.readNBytes(1048576));
        Thread.startVirtualThread(read);
        byte[] output = read.get(4, TimeUnit.SECONDS);
        if (output.length == 1048576) throw new IOException();
        List<String> lines = new String(output, StandardCharsets.UTF_8).lines().toList();
        if (lines.isEmpty()) throw new IOException();
        J v =
            HostMetrics.linux(
                lines.stream().filter(l -> l.startsWith("cpu")).toList(),
                lines.stream()
                    .filter(l -> l.startsWith("MemTotal:") || l.startsWith("MemAvailable:"))
                    .toList(),
                lines.getFirst());
        HostMetrics.summarize(j(), j("at", now(), "hosts", j("host", v)), 15000);
        return v;
      } finally {
        exec.disconnect();
      }
    } catch (JSchException e) {
      if (observed.get() != null && !observed.get().equals(row.s("fingerprint").replace("=", "")))
        throw fail(422, "SSH_HOST_KEY");
      throw fail(422, observed.get() != null ? "SSH_LOGIN" : "SSH_CONNECT");
    } finally {
      s.disconnect();
    }
  }
}
