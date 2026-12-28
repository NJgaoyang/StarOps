package com.starops;

import static com.starops.J.*;

import jakarta.servlet.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.*;

class Request {
  final String req = UUID.randomUUID().toString();
  final HttpServletRequest http;
  final HttpServletResponse res;
  final String path, key;
  final boolean write;
  String op = "", c = "", id = "";
  J b = j(), p = j(), user = j(), grant = j(), route = j(), detail = j();
  int status = 200;
  List<J> latestCollectors, chartGaps;
  final Map<String, List<J>> latencyWindows = new HashMap<>();

  Request(HttpServletRequest h, HttpServletResponse r) {
    http = h;
    res = r;
    path = h.getRequestURI().substring(7);
    key = Objects.toString(h.getHeader("Idempotency-Key"), "");
    write = !h.getMethod().equals("GET");
  }

  String origin(Settings cfg) {
    return cfg.origin().isBlank()
        ? http.getScheme() + "://" + http.getHeader("Host")
        : cfg.origin();
  }

  boolean admin() {
    return user.s("role").equals("ADMIN");
  }

  String uid() {
    return user.s("id");
  }

  boolean can(String a) {
    return admin()
        || (!a.equals("ADMIN")
            && grant.strings("actions").contains(a)
            && grant.strings("actions").containsAll(Auth.perms.obj("requires").strings(a)));
  }

  void require(String a) {
    check(!a.isEmpty() && can(a), 403, "缺少操作权限 " + a);
  }

  J receipt() {
    return j("requestId", req);
  }

  long from() {
    return p.containsKey("from") ? ms(p.s("from")) : now() - 3600000;
  }

  long to() {
    return p.containsKey("to") ? ms(p.s("to")) : now() + 1;
  }

  boolean matches(J r) {
    return !p.containsKey("q")
        || json(r.values()).toLowerCase(Locale.ROOT).contains(p.s("q").toLowerCase(Locale.ROOT));
  }

  boolean eq(J row, String... fields) {
    for (String key : fields) if (!p.s(key).isEmpty() && !p.s(key).equals(row.s(key))) return false;
    return true;
  }

  record Snapshot(String owner, String filter, List<J> rows, long at, String route, J summary) {}

  J cohort = j();

  Snapshot checked(String key) {
    Snapshot s = cache.get(key);
    check(s != null && s.at > now() - 300000 && s.owner.equals(owner()), 410, "快照过期，请重新查询");
    return s;
  }

  static final Map<String, Snapshot> cache = new ConcurrentHashMap<>();

  List<J> snapshot(String key) {
    Snapshot s = cache.get(key);
    check(s != null && s.at > now() - 300000 && s.owner.equals(owner()), 410, "快照过期，请重新查询");
    return s.rows;
  }

  String owner() {
    return uid() + "/" + user.n("version") + "/" + c;
  }

  J page(List<J> rows) {
    long size = p.n("limit", 50);
    valid(size > 0 && size <= 200);
    String cur = p.s("cursor");
    String[] parts = cur.split(":");
    valid(cur.isEmpty() || cur.matches("[a-f0-9]{64}:[0-9]{1,9}"));
    int offset = cur.isEmpty() ? 0 : Integer.parseInt(parts[1]);
    String snap = cur.isEmpty() ? p.s("snapshot") : parts[0];
    J filters = p.copy();
    filters.keySet().removeAll(List.of("cursor", "limit", "snapshot"));
    String filter = path + hex(new TreeMap<>(filters));
    long at = now();
    cache.entrySet().removeIf(e -> e.getValue().at < now() - 300000);
    if (snap.isEmpty()) {
      snap = token();
      if (rows.size() > size
          || op.endsWith("NidLogs")
          || !cohort.isEmpty()
          || op.endsWith("Nodes")
          || op.endsWith("Storage")
          || op.endsWith("Audit")) {
        while (cache.size() >= 120
            || cache.values().stream()
                    .mapToLong(
                        v -> v.rows instanceof QueryIndex ? 1 + v.rows.size() / 100 : v.rows.size())
                    .sum()
                > 80000) {
          var oldest =
              cache.entrySet().stream()
                  .min(Comparator.comparingLong(e -> e.getValue().at))
                  .orElse(null);
          if (oldest == null) break;
          cache.remove(oldest.getKey(), oldest.getValue());
        }
        cache.put(
            snap,
            new Snapshot(
                owner(),
                filter,
                rows instanceof QueryIndex ? rows : List.copyOf(rows),
                at,
                path,
                cohort));
      }
    } else {
      Snapshot s = checked(snap);
      rows = s.rows;
      cohort = s.summary;
      valid(s.filter.equals(filter));
      at = s.at;
    }
    valid(offset >= 0 && offset <= rows.size());
    int end = Math.min(rows.size(), offset + (int) size);
    var counts =
        rows instanceof QueryIndex index
            ? index.counts
            : rows.stream()
                .filter(r -> r.containsKey("state"))
                .collect(
                    java.util.stream.Collectors.groupingBy(
                        r -> r.s("state"), java.util.stream.Collectors.counting()))
                .entrySet()
                .stream()
                .map(e -> j("key", e.getKey(), "count", e.getValue()))
                .toList();
    return j(
        "counts",
        counts,
        "items",
        rows.subList(offset, end),
        "total",
        rows.size(),
        "asOf",
        iso(at),
        "partial",
        false,
        "snapshot",
        snap,
        "cursor",
        end < rows.size() ? snap + ":" + end : null,
        "warnings",
        List.of());
  }
}
