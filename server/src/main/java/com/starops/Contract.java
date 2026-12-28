package com.starops;

import static com.starops.J.*;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.*;
import org.springframework.stereotype.Component;

@Component
class Contract {
  static final J spec = resource("/contracts/openapi.json"),
      models = spec.obj("components").obj("schemas");

  record Route(Pattern regex, String method, String path, J schema) {}

  final List<Route> routes = new ArrayList<>();

  Contract() {
    spec.obj("paths")
        .forEach(
            (path, m) ->
                as(m)
                    .forEach(
                        (method, r) ->
                            routes.add(
                                new Route(
                                    Pattern.compile(
                                        path.replaceAll("\\{\\w+}", "([1-9][0-9]{0,18})")),
                                    method.toUpperCase(),
                                    path,
                                    as(r)))));
  }

  void resolve(Request x) {
    for (Route r : routes) {
      Matcher m = r.regex.matcher(x.path);
      if (!r.method.equals(x.http.getMethod()) || !m.matches()) continue;
      x.route = r.schema;
      x.op = r.schema.s("operationId");
      if (r.path.contains("{cid}")) x.c = m.group(1);
      if (m.groupCount() > 0) x.id = m.group(m.groupCount());
      for (int i = 1; i <= m.groupCount(); i++) Long.parseLong(m.group(i));
      x.status = Integer.parseInt(r.schema.obj("responses").keySet().iterator().next());
      return;
    }
    throw fail(404, "接口不存在");
  }

  void read(Request x) {
    for (J param : x.route.list("parameters")) {
      String k = param.s("name");
      if (!param.s("in").equals("query")) continue;
      String v = x.http.getParameter(k);
      if (v == null || v.isBlank()) {
        valid(!param.b("required"));
        continue;
      }
      J s = param.obj("schema");
      valid(v.length() <= 2000);
      if (s.containsKey("pattern")) valid(v.matches(s.s("pattern")));
      if (s.containsKey("enum")) valid(s.strings("enum").contains(v));
      if (s.s("type").equals("integer")) valid(Long.parseLong(v) >= 0);
      x.p.put(k, v);
    }
    if (x.p.containsKey("from") || x.p.containsKey("to"))
      valid(x.to() > x.from() && x.to() - x.from() <= 32L * 86400000);
    if (!x.write) return;
    valid(x.key.matches("[A-Za-z0-9._:-]{16,96}"));
    byte[] content;
    try {
      content = x.http.getInputStream().readNBytes(65537);
    } catch (Exception e) {
      throw fail(400, "读取请求失败");
    }
    valid(content.length < 65537);
    if (content.length > 0) {
      x.b = parse(new String(content, StandardCharsets.UTF_8));
      valid(x.b != null);
    }
    J schema = x.route.obj("requestBody").obj("content").obj("application/json").obj("schema");
    if (schema.isEmpty()) valid(x.b.isEmpty());
    else transform(x, schema, x.b, true);
  }

  Object project(Request x, Object data) {
    J schema =
        x.route
            .obj("responses")
            .obj("" + x.status)
            .obj("content")
            .obj("application/json")
            .obj("schema");
    return schema.isEmpty() ? data : transform(x, schema, data, false);
  }

  Object transform(Request x, J schema, Object value, boolean input) {
    String name = schema.s("$ref").replace("#/components/schemas/", "");
    if (!name.isEmpty()) schema = models.obj(name);
    if (value == null) throw fail(400, "字段为空");
    if (input && schema.containsKey("enum")) valid(((List<?>) schema.get("enum")).contains(value));
    switch (schema.s("type")) {
      case "object":
        {
          valid(value instanceof Map);
          J v = as(value), props = schema.obj("properties"), out = j();
          if (input)
            valid(
                v.keySet().containsAll(schema.strings("required"))
                    && props.keySet().containsAll(v.keySet()));
          for (String k : v.keySet()) {
            if (!props.containsKey(k)) continue;
            String guard = Auth.perms.obj("fieldGuards").s(name + "." + k);
            if (!input && (!guard.isEmpty() && !x.can(guard) || v.get(k) == null)) continue;
            out.put(k, transform(x, props.obj(k), v.get(k), input));
          }
          if (!input && !out.keySet().containsAll(schema.strings("required")))
            throw new IllegalStateException("Incomplete DTO " + name + " " + out.keySet());
          return out;
        }
      case "array":
        {
          valid(value instanceof Collection<?>);
          Collection<?> list = (Collection<?>) value;
          if (input)
            valid(
                list.size() >= schema.n("minItems")
                    && list.size() <= schema.n("maxItems", 500)
                    && (!schema.b("uniqueItems") || new HashSet<>(list).size() == list.size()));
          J items = schema.obj("items");
          return list.stream().map(i -> transform(x, items, i, input)).toList();
        }
      case "boolean":
        if (input) valid(value instanceof Boolean);
        return in(value.toString(), "true", "1");
      case "string":
        String str = value.toString();
        if (input)
          valid(
              value instanceof String
                  && str.length() >= schema.n("minLength")
                  && str.length() <= schema.n("maxLength", 4096)
                  && (!schema.containsKey("pattern") || str.matches(schema.s("pattern"))));
        if (!input && "date-time".equals(schema.s("format")) && str.endsWith("Z"))
          return iso(ms(str));
        return str;
      case "integer":
      case "number":
        if (input)
          valid(
              value instanceof Number n
                  && (!schema.s("type").equals("integer")
                      || n instanceof Integer
                      || n instanceof Long)
                  && (!schema.containsKey("minimum") || n.doubleValue() >= schema.num("minimum"))
                  && (!schema.containsKey("maximum") || n.doubleValue() <= schema.num("maximum")));
        return value;
      default:
        throw fail(400, "不支持的模型");
    }
  }
}
