package com.starops;

import static com.starops.J.*;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.stream.*;

class J extends LinkedHashMap<String, Object> {
  static final ObjectMapper JSON =
      new ObjectMapper()
          .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  static final SecureRandom RNG = new SecureRandom();

  static class Fault extends RuntimeException {
    int code;

    Fault(int code, String msg) {
      super(msg);
      this.code = code;
    }
  }

  static Fault fail(int status, String message) {
    return new Fault(status, message);
  }

  static void check(boolean ok, int status, String message) {
    if (!ok) throw fail(status, message);
  }

  static void valid(boolean ok) {
    check(ok, 400, "请检查参数、字段类型和取值范围");
  }

  static void version(boolean ok) {
    check(ok, 409, "数据或授权已变化，请刷新后重试");
  }

  static <T> T found(T x) {
    check(x != null, 404, "对象不存在或不可见");
    return x;
  }

  static J j(Object... pairs) {
    return new J().with(pairs);
  }

  J with(Object... pairs) {
    for (int i = 0; i < pairs.length; i += 2) {
      String k = pairs[i].toString();
      if (pairs[i + 1] == null) remove(k);
      else put(k, pairs[i + 1]);
    }
    return this;
  }

  J copy() {
    return j().merge(this);
  }

  J merge(Map<String, ?> a) {
    putAll(a);
    return this;
  }

  J only(String keys) {
    J o = j();
    for (String k : keys.split(" ")) o.with(k, get(k));
    return o;
  }

  String s(String k) {
    return Objects.toString(get(k), "");
  }

  String s(String k, String d) {
    return s(k).isEmpty() ? d : s(k);
  }

  long n(String k) {
    return n(k, 0);
  }

  long n(String k, long d) {
    return s(k).isEmpty() ? d : Long.parseLong(s(k));
  }

  double num(String k) {
    return Double.parseDouble(s(k, "0"));
  }

  boolean b(String k) {
    return "true".equalsIgnoreCase(s(k)) || "1".equals(s(k));
  }

  J obj(String k) {
    return as(get(k));
  }

  List<J> list(String k) {
    return get(k) instanceof List<?> l ? l.stream().map(J::as).toList() : List.of();
  }

  List<String> strings(String k) {
    return get(k) instanceof List<?> l ? l.stream().map(Object::toString).toList() : List.of();
  }

  static J as(Object a) {
    if (a instanceof J m) return m;
    if (a instanceof Map<?, ?> m) {
      J out = j();
      m.forEach((k, v) -> out.put(k.toString(), v));
      return out;
    }
    return a == null ? j() : parse(a.toString());
  }

  static J parse(String s) {
    try {
      return JSON.readValue(s, J.class);
    } catch (Exception e) {
      throw fail(400, "JSON 格式无效");
    }
  }

  static J resource(String path) {
    try (var f = J.class.getResourceAsStream(path)) {
      return JSON.readValue(f, J.class);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static String json(Object a) {
    try {
      return JSON.writeValueAsString(a);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static String token() {
    byte[] x = new byte[32];
    RNG.nextBytes(x);
    return HexFormat.of().formatHex(x);
  }

  static byte[] hash(String s) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static String hex(Object a) {
    return HexFormat.of().formatHex(hash(json(a)));
  }

  static long now() {
    return System.currentTimeMillis();
  }

  static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

  static String iso(long ms) {
    return java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME
        .format(Instant.ofEpochMilli(ms).atZone(BEIJING));
  }

  static String time() {
    return iso(now());
  }

  static long ms(String iso) {
    return Instant.parse(iso).toEpochMilli();
  }

  static Timestamp ts(long ms) {
    return new Timestamp(ms);
  }

  static Object date(Object a) {
    return a instanceof Timestamp t
        ? iso(t.getTime())
        : a instanceof LocalDateTime l ? iso(l.atZone(BEIJING).toInstant().toEpochMilli()) : a;
  }

  static boolean in(String x, String... options) {
    return Arrays.asList(options).contains(x);
  }

  static String safe(String s) {
    return s.replaceAll(
            "(?is)(https?://|password|secret|token|authorization|bearer"
                + " |api[_-]?key|stmt[=:]|sql[=:]|access[_-]?key|private"
                + " key|\\b(?:select|insert|update|delete|alter|drop|merge|truncate|create|grant|show|with|explain)\\b).*",
            "[已脱敏]")
        .replaceAll("[\\p{Cntrl}]", " ");
  }
}
