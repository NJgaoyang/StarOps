package com.starops;

import static com.starops.J.*;

import com.jcraft.jsch.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/** Read only FE audit records. Never pass paths to a shell or persist unmasked log bytes. */
final class SshAudit {
  private static final String FILE = "fe.audit.log";
  private static final int LIMIT = AuditReader.BLOCK;
  private final ChannelSftp channel;
  private final String dir;

  static String directory(String input) {
    String d = input.strip().replaceFirst("/+$", "");
    if (input.isBlank()) return "";
    check(
        d.length() <= 384
            && d.matches("(/[a-zA-Z0-9_@+.-]+)+")
            && Arrays.stream(d.split("/")).noneMatch(x -> in(x, ".", "..")),
        422,
        "请填写绝对日志目录，不能包含通配符或相对路径");
    return d;
  }

  SshAudit(ChannelSftp channel, J host) throws Exception {
    this.channel = channel;
    String d = directory(host.s("auditDir"));
    if (!d.isEmpty()) {
      dir = d;
      return;
    }
    Set<String> choices =
        new LinkedHashSet<>(
            List.of(
                "/opt/starrocks/fe/log",
                "/opt/starrocks/log",
                "/opt/fe/log",
                "/data/starrocks/fe/log",
                "/data/software/starrocks/fe/log",
                "/usr/local/starrocks/fe/log",
                "/usr/local/StarRocks/fe/log",
                "/var/log/starrocks/fe"));
    String home = channel.getHome();
    if (home.matches("(/[a-zA-Z0-9_@+.-]+)+")) {
      choices.add(home + "/starrocks/fe/log");
      choices.add(home + "/fe/log");
    }
    for (String parent : List.of("/opt", "/data/software", "/data", "/usr/local")) {
      try {
        channel.ls(
            parent,
            entry -> {
              if (entry.getAttrs().isDir()
                  && entry.getFilename().matches("(?i)starrocks[-_.a-z0-9]*"))
                choices.add(parent + "/" + entry.getFilename() + "/fe/log");
              return choices.size() >= 36
                  ? ChannelSftp.LsEntrySelector.BREAK
                  : ChannelSftp.LsEntrySelector.CONTINUE;
            });
      } catch (SftpException e) {
        if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE && e.id != ChannelSftp.SSH_FX_PERMISSION_DENIED)
          throw e;
      }
    }
    String selected = null;
    boolean denied = false;
    for (String option : choices) {
      try {
        String path = option + "/" + FILE;
        if (!channel.lstat(path).isReg() || !channel.realpath(path).equals(path)) {
          denied = true;
          continue;
        }
        check(selected == null, 422, "SSH_AUDIT_MULTIPLE");
        selected = option;
      } catch (SftpException e) {
        if (e.id == ChannelSftp.SSH_FX_PERMISSION_DENIED) denied = true;
        else if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw e;
      }
    }
    check(selected != null, 422, denied ? "SSH_AUDIT_DENIED" : "SSH_AUDIT_NOT_FOUND");
    dir = selected;
  }

  static String read(Settings cfg, J host, AuditReader reader, String c, String nid)
      throws Exception {
    AtomicReference<String> observed = new AtomicReference<>();
    Session session = SshMetrics.session(cfg, host, false);
    boolean connected = false;
    try {
      Hosts.verifyHost(session, host.s("fingerprint"), observed::set);
      session.connect(4500);
      connected = true;
      Thread watchdog =
          Thread.startVirtualThread(
              () -> {
                try {
                  Thread.sleep(12000);
                  session.disconnect();
                } catch (InterruptedException ignored) {
                }
              });
      try {
        ChannelSftp channel = (ChannelSftp) session.openChannel("sftp");
        channel.connect(4000);
        SshAudit source = new SshAudit(channel, host);
        return source.scan(
            reader, c, nid, hex(List.of(host.s("address"), host.s("fingerprint"), source.dir)));
      } finally {
        watchdog.interrupt();
      }
    } catch (JSchException e) {
      if (connected) throw fail(422, "SSH_SFTP");
      if (observed.get() != null && !observed.get().equals(host.s("fingerprint").replace("=", "")))
        throw fail(422, "SSH_HOST_KEY");
      throw fail(422, observed.get() != null ? "SSH_LOGIN" : "SSH_CONNECT");
    } catch (SftpException e) {
      throw fail(
          422,
          switch (e.id) {
            case ChannelSftp.SSH_FX_NO_SUCH_FILE -> "SSH_AUDIT_NOT_FOUND";
            case ChannelSftp.SSH_FX_PERMISSION_DENIED -> "SSH_AUDIT_DENIED";
            default -> "SSH_AUDIT_READ";
          });
    } catch (IOException e) {
      throw fail(422, "SSH_AUDIT_READ");
    } finally {
      session.disconnect();
    }
  }

  private record Log(String path, long size, byte[] prefix) {
    boolean matches(J cursor) {
      int n = (int) cursor.n("length");
      return n > 0
          && n <= prefix.length
          && cursor.s("prefix").equals(hex(Arrays.copyOf(prefix, n)))
          && size >= cursor.n("offset");
    }
  }

  private Log inspect(String name) throws Exception {
    String path = dir + "/" + name;
    var stat = channel.lstat(path);
    check(stat.isReg() && channel.realpath(path).equals(path), 422, "SSH_AUDIT_DENIED");
    return new Log(path, stat.getSize(), bytes(path, 0, (int) Math.min(128, stat.getSize())));
  }

  private byte[] bytes(String path, long offset, int count) throws Exception {
    try (InputStream in = channel.get(path, null, offset)) {
      byte[] b = in.readNBytes(count);
      check(b.length == count, 422, "SSH_AUDIT_READ");
      return b;
    }
  }

  // SFTP v3 has no inode. Identify the last generation by its prefix and follow a rename
  // through the bounded set of recent, uncompressed audit files before consuming the active file.
  private List<Log> rotation(J cursor) throws Exception {
    List<ChannelSftp.LsEntry> files = new ArrayList<>();
    channel.ls(
        dir,
        entry -> {
          if (entry.getAttrs().isReg()
              && entry.getFilename().matches("fe[.]audit[.]log[.-][0-9.-]+")) {
            files.add(entry);
            if (files.size() > 32)
              files.remove(
                  Collections.min(files, Comparator.comparingInt(f -> f.getAttrs().getMTime())));
          }
          return ChannelSftp.LsEntrySelector.CONTINUE;
        });
    files.sort(
        Comparator.comparingInt((ChannelSftp.LsEntry f) -> f.getAttrs().getMTime())
            .thenComparing(ChannelSftp.LsEntry::getFilename)
            .reversed());
    LinkedList<Log> logs = new LinkedList<>();
    for (var entry : files) {
      Log log = inspect(entry.getFilename());
      logs.addFirst(log);
      if (log.matches(cursor)) return logs;
    }
    return List.of();
  }

  String scan(AuditReader reader, String c, String nid, String source) throws Exception {
    Log current = inspect(FILE);
    if (reader != null) scan(reader, c, nid, source, current);
    return current.path();
  }

  private void scan(AuditReader reader, String c, String nid, String source, Log current)
      throws Exception {
    Db db = reader.db;
    String key = "ssh.audit." + nid;
    J cursor = db.doc(c, key);
    boolean first = !source.equals(cursor.s("source"));
    List<Log> logs = new ArrayList<>();
    boolean missing = false;
    if (!first && !current.matches(cursor)) {
      logs.addAll(rotation(cursor));
      missing = logs.isEmpty();
    }
    logs.add(current);
    long offset = first || missing ? 0 : cursor.n("offset");
    long since =
        db.count(
            "select cast(unix_timestamp(created_at)*1000 as unsigned) from sr_cluster where id=?",
            c);
    boolean skipping = !first && !missing && cursor.b("skipLong");
    int budget = 4;
    for (Log log : logs) {
      if (log.size() == 0) {
        offset = 0;
        continue;
      }
      String name = log.path().substring(dir.length() + 1);
      boolean tail = first && log.size() > LIMIT;
      if (tail) offset = log.size() - LIMIT - 1;
      while (offset < log.size()) {
        if (budget-- <= 0) return;
        AuditReader.Window window;
        try (InputStream in = channel.get(log.path(), null, offset)) {
          // A first tail starts one byte before the historical window, inside an unknown line.
          window = AuditReader.readWindow(in, log.size() - offset, skipping || tail);
        }
        tail = false;
        Log after = inspect(name);
        check(
            after.size() >= log.size()
                && Arrays.equals(log.prefix(), Arrays.copyOf(after.prefix(), log.prefix().length)),
            422,
            "SSH_AUDIT_READ");
        AuditReader.Parsed batch = window.parse(nid, since);
        if (batch.end() == 0) break;
        offset += batch.end();
        skipping = window.skipping();
        J next =
            j(
                "source",
                source,
                "length",
                log.prefix().length,
                "prefix",
                hex(log.prefix()),
                "offset",
                offset,
                "skipLong",
                skipping,
                "lastBatch",
                batch.rows().size());
        boolean gap = missing;
        db.atomic(
            () -> {
              if (gap || batch.malformed() > 0 || window.oversized())
                db.run(
                    "insert into collector_gap"
                        + " values(null,?,'audit_file',?,now(3),now(3),?,'OPEN',null)",
                    c,
                    nid,
                    window.oversized() ? "AUDIT_LINE_LONG" : gap ? "ROTATION" : "MALFORMED");
              new AuditBatch(reader.queries, c).save(batch.rows());
              db.save(c, key, next);
              return null;
            });
        missing = false;
      }
      offset = 0;
      skipping = false;
    }
  }
}
