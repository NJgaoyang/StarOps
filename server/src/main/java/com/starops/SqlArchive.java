package com.starops;

import static com.starops.J.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.*;

/** Explicit, short retention only. A management database backup alone cannot reveal SQL. */
final class SqlArchive {
  final Db db;
  final Settings cfg;

  SqlArchive(Db db, Settings cfg) {
    this.db = db;
    this.cfg = cfg;
  }

  static byte[] crypt(Properties p, String context, byte[] nonce, byte[] data, int mode)
      throws Exception {
    byte[] secret = Base64.getDecoder().decode(p.getProperty("keyBase64"));
    valid(secret.length == 32);
    var cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(mode, new SecretKeySpec(secret, "AES"), new GCMParameterSpec(128, nonce));
    cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
    return cipher.doFinal(data);
  }

  Properties policy(String c) {
    var p = cfg.secret("raw_" + c);
    valid(
        "true".equals(p.getProperty("enabled"))
            && p.getProperty("version", "").matches("[a-zA-Z0-9_-]{1,64}"));
    return p;
  }

  void save(String c, String id, String sql, long received) {
    if (cfg.mock()
        || sql.isBlank()
        || sql.length() > 65535
        || !Files.isRegularFile(Path.of(cfg.secretDir(), "raw_" + c))) return;
    try {
      Properties p = policy(c);
      String version = p.getProperty("version");
      long minutes = Long.parseLong(p.getProperty("ttlMinutes", "60"));
      valid(minutes >= 1 && minutes <= 1440);
      long expires = Math.min(received, now()) + minutes * 60000;
      if (expires <= now()) return;
      byte[] nonce = new byte[12];
      RNG.nextBytes(nonce);
      byte[] encrypted =
          crypt(
              p,
              c + "/" + id + "/" + version,
              nonce,
              sql.getBytes(StandardCharsets.UTF_8),
              Cipher.ENCRYPT_MODE);
      db.run(
          "insert into sql_archive values(?,?,?,?,?,?) on duplicate key update"
              + " execution_id=execution_id",
          c,
          id,
          version,
          nonce,
          encrypted,
          ts(expires));
    } catch (Exception unavailable) {
      db.save(c, "archiveHealth", j("failure", "ARCHIVE_UNAVAILABLE", "at", time()));
    }
  }

  J reveal(String c, String id) {
    J row =
        db.one(
            "select key_version v,nonce,ciphertext,expires_at expiry from sql_archive where"
                + " cluster_id=? and execution_id=? and expires_at>now(3)",
            c,
            id);
    check(row != null, 422, "未授权留存原文或已过期，仅提供脱敏摘要");
    try {
      Properties p = policy(c);
      valid(p.getProperty("version").equals(row.s("v")));
      byte[] plain =
          crypt(
              p,
              c + "/" + id + "/" + row.s("v"),
              (byte[]) row.get("nonce"),
              (byte[]) row.get("ciphertext"),
              Cipher.DECRYPT_MODE);
      return j(
          "text",
          new String(plain, StandardCharsets.UTF_8),
          "expiresAt",
          iso(Math.min(now() + 60000, ms(row.s("expiry")))));
    } catch (Exception unavailable) {
      throw fail(422, "原文不可用，请核对留存策略和密钥版本");
    }
  }
}
