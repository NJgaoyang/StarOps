package com.starops;

import static com.starops.J.*;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.*;
import org.springframework.stereotype.Component;

/** Read only complete local records from an operator-provided, read-only per-FE mount. */
@Component
class AuditReader {
  final Db db;
  final Queries queries;
  final Settings cfg;

  AuditReader(Db db, Queries q, Settings cfg) {
    this.db = db;
    this.queries = q;
    this.cfg = cfg;
  }

  static J decode(String line) {
    int head = line.indexOf("[query]");
    if (head < 0) return null;
    String body = line.substring(head + 7).strip();
    J r = j();
    if (body.startsWith("{")) parse(body).forEach((k, v) -> r.with(k.toLowerCase(Locale.ROOT), v));
    else {
      int stmt = body.indexOf("|Stmt=");
      if (stmt >= 0) {
        int end = body.lastIndexOf("|Digest=");
        if (end < stmt) end = body.lastIndexOf("|PlanCpuCost=");
        r.with("stmt", body.substring(stmt + 6, end > stmt ? end : body.length()));
        body = body.substring(0, stmt);
      }
      for (String pair : body.split("\\|")) {
        int cut = pair.indexOf('=');
        if (cut > 0)
          r.putIfAbsent(pair.substring(0, cut).toLowerCase(Locale.ROOT), pair.substring(cut + 1));
      }
    }
    if (!r.s("queryid").matches("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        || !r.s("timestamp").matches("\\d{13}")) return null;
    String state =
        switch (r.s("state")) {
          case "EOF", "OK", "FINISHED" -> "SUCCESS";
          case "ERR", "FAILED" -> "FAILED";
          case "CANCELLED", "TIMEOUT" -> r.s("state");
          default -> "UNKNOWN";
        };
    long start = r.n("timestamp");
    Long duration = Queries.positive(r, "time");
    return j(
        "origin",
        "AUDIT",
        "queryId",
        r.s("queryid"),
        "startedAt",
        iso(start),
        "finishedAt",
        duration == null ? null : iso(start + duration),
        "durationMs",
        duration,
        "state",
        state,
        "isQuery",
        r.get("isquery"),
        "auditClient",
        r.s("client"),
        "sql",
        r.get("stmt"),
        "database",
        r.get("db"),
        "account",
        r.get("user"),
        "scanRows",
        Queries.positive(r, "scanrows"),
        "scanBytes",
        Queries.positive(r, "scanbytes"),
        "returnRows",
        Queries.positive(r, "returnrows"),
        "queueMs",
        Queries.positive(r, "pendingtimems"),
        "cpuNs",
        Queries.positive(r, "cpucostns"),
        "peakMemBytes",
        Queries.positive(r, "memcostbytes"));
  }

  record Source(Path path, String oldCluster, String oldNode, long since) {}

  private final Map<String, Source> matched = new java.util.concurrent.ConcurrentHashMap<>();

  static boolean readable(Path dir) {
    try {
      Path file = dir.resolve("fe.audit.log");
      return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
          && file.equals(file.toRealPath())
          && Files.isReadable(file);
    } catch (Exception e) {
      return false;
    }
  }

  // Only use authorized directories inside this installation. A cluster name or IP alone
  // cannot establish that another registration's audit stream belongs to the same FE.
  Source find(String c, J fe, List<String> seeds) {
    String nid = fe.s("id");
    if (!c.isEmpty() && !nid.isEmpty() && readable(directory(c, nid)))
      return new Source(directory(c, nid), "", "", 0);
    String identity = fe.s("engineId");
    if (!identity.matches("[0-9]+:[^/]{1,120}") || seeds.isEmpty()) return null;
    long since =
        c.isBlank()
            ? 0
            : db.count(
                "select cast(unix_timestamp(created_at)*1000 as unsigned) from sr_cluster where"
                    + " id=?",
                c);
    if (identity.matches("[0-9]+:[A-Za-z0-9_.-]+")) {
      Path stable = directory("by-fe", identity);
      if (readable(stable)) return new Source(stable, "", "", since);
    }
    for (J old :
        db.rows(
            """
select n.cluster_id cid,n.id,s.seeds_json seeds from sr_node n join sr_cluster s on n.cluster_id=s.id
where s.enabled=0 and n.node_kind='FE' and binary n.engine_id=? and n.host_name=? and n.service_port=? and n.query_port=?
order by n.cluster_id desc
""",
            identity,
            fe.s("host"),
            fe.n("servicePort"),
            fe.n("queryPort"))) {
      if (Collections.disjoint(seeds, Cluster.seeds(old))) continue;
      Path path = directory(old.s("cid"), old.s("id"));
      if (readable(path)) return new Source(path, old.s("cid"), old.s("id"), since);
    }
    return null;
  }

  J match(String c, List<J> nodes, List<String> seeds) {
    J result = j();
    for (J fe : nodes)
      if (fe.s("kind").equals("FE")) {
        Source src = find(c, fe, seeds);
        String nid = fe.s("id");
        if (src == null) matched.remove(nid);
        else {
          matched.put(nid, src);
          result.with(nid, src.oldNode().isBlank() ? "FE 审计日志" : "按 FE 身份匹配原审计日志");
        }
      }
    return result;
  }

  Path directory(String c, String nid) {
    return Path.of(cfg.secretDir())
        .toAbsolutePath()
        .normalize()
        .getParent()
        .resolve("audit")
        .resolve(c)
        .resolve(nid);
  }

  boolean mounted(String c, String nid) {
    Source src = matched.get(nid);
    return readable(src == null ? directory(c, nid) : src.path());
  }

  boolean poll(String c, String nid) throws Exception {
    Source src = matched.getOrDefault(nid, new Source(directory(c, nid), "", "", 0));
    Path dir = src.path();
    valid(dir.equals(dir.toRealPath()));
    Path current = dir.resolve("fe.audit.log");
    valid(current.equals(current.toRealPath()) && Files.isRegularFile(current));
    List<Path> candidates;
    try (var files = Files.list(dir)) {
      candidates =
          files
              .filter(
                  p ->
                      p.getFileName().toString().matches("fe\\.audit\\.log(?:[.-][0-9.-]+)?")
                          && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
              .sorted(Comparator.comparingLong((Path p) -> p.toFile().lastModified()).reversed())
              .limit(32)
              .toList();
    }
    // Each generation advances independently, including complete lines appended after a rename.
    boolean more = scan(c, nid, current, src);
    for (Path file : candidates) if (!file.equals(current) && scan(c, nid, file, src)) return true;
    return more;
  }

  boolean scan(String c, String nid, Path file, Source src) throws Exception {
    valid(file.equals(file.toRealPath()));
    var attr = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    String generation = attr.fileKey().toString();
    String key = "file." + nid + "." + hex(generation);
    J old = db.doc(c, key);
    // The new registration owns independent checkpoints and never inherits credentials or rows.
    if (old.isEmpty() && !src.oldNode().isEmpty())
      old = db.doc(src.oldCluster(), "file." + src.oldNode() + "." + hex(generation));
    long offset = old.n("offset");
    byte[] prefix;
    try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
      prefix = stream.readNBytes(128);
    }
    boolean hadCursor = !old.isEmpty();
    boolean reset =
        offset > attr.size() || old.containsKey("prefix") && !old.s("prefix").equals(hex(prefix));
    if (!reset && offset == attr.size()) return false;
    long start = reset ? 0 : offset;
    boolean skipping = !reset && old.b("skipLong");
    Window window;
    try (FileChannel channel =
        FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      channel.position(start);
      window =
          readWindow(
              java.nio.channels.Channels.newInputStream(channel), attr.size() - start, skipping);
    }
    valid(
        generation.equals(
            Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                .fileKey()
                .toString()));
    Parsed parsed = window.parse(nid, src.since());
    int end = parsed.end();
    List<J> batch = parsed.rows();
    int malformed = parsed.malformed();
    if (end == 0) return false;
    long next = start + end;
    int bad = malformed;
    db.atomic(
        () -> {
          if (reset && hadCursor || bad > 0 || window.oversized())
            db.run(
                "insert into collector_gap"
                    + " values(null,?,'audit_file',?,now(3),now(3),?,'OPEN',null)",
                c,
                nid,
                window.oversized() ? "AUDIT_LINE_LONG" : reset ? "ROTATION" : "MALFORMED");
          new AuditBatch(queries, c).save(batch);
          db.save(
              c,
              key,
              j(
                  "offset",
                  next,
                  "skipLong",
                  window.skipping(),
                  "generation",
                  generation,
                  "prefix",
                  prefix.length == 128 ? hex(prefix) : null,
                  "lastBatch",
                  batch.size()));
          return null;
        });
    return next < attr.size();
  }

  static final int BLOCK = 2 * 1024 * 1024;
  static final int MAX_LINE = 4 * BLOCK;

  // At most one oversized record per window. Never decode the suffix of a discarded line.
  record Window(byte[] data, int consumed, boolean oversized, boolean skipping) {
    Parsed parse(String nid, long since) {
      return consumed > 0
          ? new Parsed(List.of(), consumed, 0)
          : parseLines(nid, data, data.length, since);
    }
  }

  static Window readWindow(InputStream in, long remaining, boolean skipping) throws IOException {
    byte[] data = new byte[(int) Math.min(BLOCK, remaining)];
    int pos = 0;
    while (true) {
      int n = data.length - pos;
      if (in.readNBytes(data, pos, n) != n) throw new EOFException();
      for (int i = pos; i < data.length; i++) {
        if (data[i] != '\n') continue;
        if (skipping) return new Window(data, i + 1, false, false);
        // An extended read is only for the first line. Leave later records for the next batch.
        return new Window(pos == 0 ? data : Arrays.copyOf(data, i + 1), 0, false, false);
      }
      if (skipping || data.length > MAX_LINE) return new Window(data, data.length, !skipping, true);
      if (data.length == remaining) return new Window(data, 0, false, false);
      pos = data.length;
      data = Arrays.copyOf(data, (int) Math.min(remaining, Math.min(MAX_LINE + 1, pos + BLOCK)));
    }
  }

  record Parsed(List<J> rows, int end, int malformed) {}

  static Parsed parseLines(String nid, byte[] content, int size, long since) {
    int end = 0;
    List<J> batch = new ArrayList<>();
    int malformed = 0;
    for (int i = 0; i < size && batch.size() < 1000; i++)
      if (content[i] == '\n') {
        try {
          J item = decode(new String(content, end, i - end, StandardCharsets.UTF_8));
          if (item != null && (since == 0 || ms(item.s("startedAt")) >= since))
            batch.add(item.with("feNodeId", nid));
        } catch (RuntimeException e) {
          malformed++;
        }
        end = i + 1;
      }

    return new Parsed(batch, end, malformed);
  }
}
