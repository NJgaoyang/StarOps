import { syntaxTree, syntaxTreeAvailable } from "@codemirror/language";
import { MySQL } from "@codemirror/lang-sql";

// 使用编辑器的 SQL 语法树，避免把字符串和标识符里的分号当成分隔符。
export function sqlTarget(state) {
  const { from, to, empty } = state.selection.main;
  if (!empty)
    return { sql: state.sliceDoc(from, to).trim(), selected: to - from };

  const tree = syntaxTreeAvailable(state, state.doc.length)
    ? syntaxTree(state)
    : MySQL.language.parser.parse(state.doc.toString());
  const next = tree.topNode.childAfter(from);
  const prev = tree.topNode.childBefore(from);
  const line = state.doc.lineAt(from);
  // 语句起点优先。行末分号之后仍属于当前行，缩进属于本行后面的语句。
  let node;
  if (next && next.from <= from) node = next;
  else if (prev && prev.to >= line.from) node = prev;
  else if (next && next.from <= line.to) node = next;
  else if (!prev || !next) node = prev || next;
  const sql =
    node?.name === "Statement" ? state.sliceDoc(node.from, node.to).trim() : "";
  return { sql: sql === ";" ? "" : sql, selected: 0, from: node?.from ?? 0 };
}
