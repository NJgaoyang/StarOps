import test from "node:test";
import assert from "node:assert/strict";
import { EditorState } from "@codemirror/state";
import { MySQL, sql } from "@codemirror/lang-sql";
import { sqlTarget } from "../src/sqlStatement.mjs";

function at(text) {
  const anchor = text.indexOf("|");
  const doc = text.replace("|", "");
  const head = doc.indexOf("|");
  return sqlTarget(
    EditorState.create({
      doc: doc.replace("|", ""),
      selection: { anchor, head: head < 0 ? anchor : head },
      extensions: [sql({ dialect: MySQL })],
    }),
  );
}
test("光标定位同一行、跨行和紧邻分号的语句", () => {
  assert.equal(at("|select 1;select 2;").sql, "select 1;");
  assert.equal(at("select 1;|select 2;").sql, "select 2;");
  assert.equal(at("select 1; sel|ect 2; select 3").sql, "select 2;");
  assert.equal(at("select 1;\n|   select\n2;\nselect 3").sql, "select\n2;");
  assert.equal(at("select 1;\n   select\n2;|\nselect 3").sql, "select\n2;");
  assert.equal(at("select 1;\nselect 2;\n|").sql, "select 2;");
});
test("不在引号和注释内拆分，保留多行子查询", () => {
  const s = "SELECT ';' AS `a;b` FROM (SELECT 2) t;";
  assert.equal(
    at("select 1; " + s.replace("FROM", "F|ROM") + " select 3;").sql,
    s,
  );
  assert.equal(at("select 1; -- note;\n select |2;").sql, "select 2;");
  assert.equal(at("select 1; /* no|te; */ select 2;").sql, "");
  assert.equal(at("select 1;\n|\nselect 2;").sql, "");
  assert.equal(at("select 1;\n;|").sql, "");
  assert.equal(at("|").sql, "");
});
test("选区优先，空白选区不回退，跨语句选区交由后端拒绝", () => {
  assert.deepEqual(at("select 1; |select 2| limit 1;"), {
    sql: "select 2",
    selected: 8,
  });
  assert.deepEqual(at("select 1;|  |select 2;"), { sql: "", selected: 2 });
  assert.equal(
    at("|select 1; select 2;| select 3;").sql,
    "select 1; select 2;",
  );
});
