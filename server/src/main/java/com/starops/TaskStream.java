package com.starops;

import static com.starops.J.*;

import jakarta.servlet.http.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Only event numbers are cursors. No JDBC connection is retained while the client waits. */
@RestController
class TaskStream {
  final Api api;
  final Semaphore seats = new Semaphore(64);

  final AlertSignals alerts;

  TaskStream(Api api, AlertSignals alerts) {
    this.api = api;
    this.alerts = alerts;
  }

  @GetMapping(
      path = "/api/v1/clusters/{cid}/alerts/stream",
      produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  SseEmitter alerts(HttpServletRequest http, HttpServletResponse response) {
    Request x = new Request(http, response);
    try {
      api.contract.resolve(x);
      api.contract.read(x);
      api.authorize(x, false);
      check(seats.tryAcquire(), 429, "订阅已满");
    } catch (Fault e) {
      throw new ResponseStatusException(HttpStatusCode.valueOf(e.code));
    }
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("X-Accel-Buffering", "no");
    var emitter = new SseEmitter(310000L);
    var sub = new AlertSignals.Listener(x.c, new ArrayBlockingQueue<>(128));
    alerts.listeners.add(sub);
    emitter.onCompletion(() -> alerts.listeners.remove(sub));
    emitter.onTimeout(() -> alerts.listeners.remove(sub));
    emitter.onError(e -> alerts.listeners.remove(sub));
    Thread.startVirtualThread(
        () -> {
          try {
            long until = now() + 300000;
            emitter.send(SseEmitter.event().name("ready").reconnectTime(1200).data("{}"));
            while (alerts.listeners.contains(sub) && now() < until) {
              AlertChange event = sub.changes().poll(15, TimeUnit.SECONDS);
              if (event == null) {
                emitter.send(SseEmitter.event().comment("heartbeat"));
                continue;
              }
              try {
                api.authorize(x, false);
              } catch (Fault ex) {
                emitter.send(SseEmitter.event().name("revoked").data("{}"));
                break;
              }
              emitter.send(
                  SseEmitter.event()
                      .data(
                          json(
                              j(
                                  "id",
                                  event.incident(),
                                  "severity",
                                  event.severity(),
                                  "message",
                                  event.message()))));
            }
          } catch (Exception ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
          } finally {
            alerts.listeners.remove(sub);
            seats.release();
            emitter.complete();
          }
        });
    return emitter;
  }

  @GetMapping(
      path = "/api/v1/clusters/{cid}/desk/stream",
      produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  SseEmitter checkStream(HttpServletRequest http, HttpServletResponse response) {
    Request x = new Request(http, response);
    try {
      api.contract.resolve(x);
      api.contract.read(x);
      api.authorize(x, false);
      check(seats.tryAcquire(), 429, "订阅已满");
      response.setHeader("Cache-Control", "no-store");
      response.setHeader("X-Accel-Buffering", "no");
      var stream = new SseEmitter(6000L);
      Thread.startVirtualThread(
          () -> {
            try {
              stream.send(SseEmitter.event().data("start"));
              Thread.sleep(1200);
              stream.send(SseEmitter.event().data("end"));
              stream.complete();
            } catch (Exception e) {
              stream.completeWithError(e);
            } finally {
              seats.release();
            }
          });
      return stream;
    } catch (Fault e) {
      throw new ResponseStatusException(HttpStatusCode.valueOf(e.code));
    }
  }

  @GetMapping(
      path = "/api/v1/clusters/{cid}/tasks/{tid}/events",
      produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  SseEmitter open(HttpServletRequest http, HttpServletResponse response) {
    Request x = new Request(http, response);
    try {
      api.contract.resolve(x);
      api.contract.read(x);
      api.authorize(x, false);
      api.db.need("select id from op_task where cluster_id=? and id=?", x.c, x.id);
      String header = Objects.toString(http.getHeader("Last-Event-ID"), "0");
      valid(header.matches("[0-9]{1,18}"));
      long after = Math.max(x.p.n("after"), Long.parseLong(header));
      check(seats.tryAcquire(), 429, "订阅已满");
      response.setHeader("Cache-Control", "no-store");
      response.setHeader("X-Accel-Buffering", "no");
      var emitter = new SseEmitter(65000L);
      AtomicBoolean closed = new AtomicBoolean();
      emitter.onCompletion(() -> closed.set(true));
      emitter.onTimeout(() -> closed.set(true));
      emitter.onError(e -> closed.set(true));
      Thread.startVirtualThread(() -> run(x, emitter, after, closed));
      return emitter;
    } catch (Fault e) {
      api.audit(x, "REJECT_" + e.code);
      throw new ResponseStatusException(HttpStatusCode.valueOf(e.code));
    } catch (Exception e) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
    }
  }

  void run(Request x, SseEmitter emitter, long after, AtomicBoolean closed) {
    try {
      long until = now() + 55000, beat = 0;
      while (!closed.get() && now() < until) {
        try {
          api.authorize(x, false);
        } catch (Fault e) {
          emitter.send(SseEmitter.event().name("revoked").data("{}"));
          break;
        }
        J task =
            api.db.need(
                "select last_event_no lastNo,ended_at done from op_task where cluster_id=? and"
                    + " id=?",
                x.c,
                x.id);
        var batch =
            api.db.rows(
                "select event_no eventNo,level_code level,event_type type,happened_at"
                    + " time,message_masked message from op_event where cluster_id=? and task_id=?"
                    + " and event_no>? order by event_no limit 200",
                x.c,
                x.id,
                after);
        if ((batch.isEmpty() && task.n("lastNo") > after)
            || (!batch.isEmpty() && batch.getFirst().n("eventNo") != after + 1))
          emitter.send(SseEmitter.event().name("gap").data("{}"));
        for (J row : batch) {
          after = row.n("eventNo");
          emitter.send(SseEmitter.event().id("" + after).data(json(row)));
        }
        if (task.containsKey("done") && (batch.isEmpty() || after >= task.n("lastNo"))) break;
        if (batch.size() == 200) continue;
        if (now() >= beat) {
          emitter.send(SseEmitter.event().comment("heartbeat").reconnectTime(1200));
          beat = now() + 10000;
        }
        Thread.sleep(850);
      }
    } catch (Exception e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
    } finally {
      seats.release();
      if (!closed.get()) emitter.complete();
    }
  }
}
