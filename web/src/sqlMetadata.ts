import { syntaxTree } from "@codemirror/language";
import type { EditorState } from "@codemirror/state";
import type { Completion } from "@codemirror/autocomplete";
import {
  fieldLabel,
  tableLabel,
  type Entry,
  type Catalog,
} from "./editorCatalog";

type Relation = {
  db: string;
  table: string;
  alias?: string;
  start: number;
  end: number;
};
export const cleanName = (text: string) => text.replaceAll("`", "").trim();
const same = (a: string, b: string) => a?.toLowerCase() === b?.toLowerCase();

// 只分析 FROM / JOIN 后的标识符；字符串和注释不参与别名解析。
export function relations(state: EditorState, database?: string) {
  const refs: Relation[] = [];
  syntaxTree(state).iterate({
    enter(n) {
      if (
        n.name !== "Keyword" ||
        !/^(from|join)$/i.test(state.sliceDoc(n.from, n.to))
      )
        return;
      const source = n.node.nextSibling;
      if (
        !source ||
        !["Identifier", "QuotedIdentifier", "CompositeIdentifier"].includes(
          source.name,
        )
      )
        return;
      const names = state
        .sliceDoc(source.from, source.to)
        .split(".")
        .map(cleanName);
      const table = names.pop(),
        db = names.pop() || database;
      if (!table || !db) return;
      let next = source.nextSibling;
      if (
        next?.name === "Keyword" &&
        /^as$/i.test(state.sliceDoc(next.from, next.to))
      )
        next = next.nextSibling;
      const alias =
        next && ["Identifier", "QuotedIdentifier"].includes(next.name)
          ? cleanName(state.sliceDoc(next.from, next.to))
          : undefined;
      refs.push({ db, table, alias, start: source.from, end: source.to });
    },
  });
  return refs;
}

export function metadata(props: {
  hints: any[];
  database?: string;
  catalog: Catalog;
}) {
  async function databases() {
    const result = (await props.catalog.load()).items.map((d) => d.name);
    return [...new Set([props.database, ...result].filter(Boolean))];
  }
  function localTables() {
    const tables = new Map<string, Entry>();
    for (const col of props.hints)
      if (!tables.has(col.object))
        tables.set(col.object, {
          name: col.object,
          type: "",
          tableComment: col.tableComment,
        });
    return [...tables.values()];
  }
  async function tables(db: string) {
    if (db === props.database && props.hints.length) return localTables();
    return (await props.catalog.load(db)).items;
  }
  async function columns(db: string, table: string): Promise<Entry[]> {
    if (db === props.database) {
      const local = props.hints.filter((c) => c.object === table);
      if (local.length) return local;
    }
    return (await props.catalog.load(db, table)).items;
  }
  async function resolve(db: string, table: string) {
    const name = (await databases()).find((n) => same(n, db));
    if (!name) return;
    const entries = await tables(name);
    const row =
      entries.find((t) => t.name === table) ||
      entries.find((t) => same(t.name, table));
    if (row) return { db: name, row };
  }
  const columnOption = (col: Entry, source: string): Completion => ({
    label: col.name,
    type: "property",
    detail: [col.type, fieldLabel(col), source]
      .filter((v) => v && v !== "暂无中文注释")
      .join(" · "),
    boost: 70,
  });
  const tableOption = (db: string, row: Entry): Completion => ({
    label: row.name,
    type: "class",
    detail: tableLabel(db, row) || "表 · " + db,
    boost: 75,
    info: () => preview(db, row),
  });
  async function qualified(state: EditorState, before: string) {
    const match = before.match(
      /((?:`[^`]+`|[\p{L}\p{N}_]+)(?:\s*\.\s*(?:`[^`]+`|[\p{L}\p{N}_]+))?)\s*\.\s*$/u,
    );
    if (!match) return;
    const parts = match[1].split(".").map(cleanName);
    if (parts.length === 1) {
      const ref = relations(state, props.database).find(
        (r) => same(r.alias, parts[0]) || same(r.table, parts[0]),
      );
      if (!ref || /\b(from|join)\s*$/i.test(before.slice(0, match.index))) {
        const db = (await databases()).find((n) => same(n, parts[0]));
        if (db) return (await tables(db)).map((t) => tableOption(db, t));
      }
      if (ref) parts.splice(0, 1, ref.db, ref.table);
      else if (props.database) parts.unshift(props.database);
    }
    const found = await resolve(parts[0], parts[1]);
    return found
      ? (await columns(found.db, found.row.name)).map((c) =>
          columnOption(c, found.row.name),
        )
      : [];
  }
  async function preview(db: string, row: Entry) {
    const cols = await columns(db, row.name);
    const panel = document.createElement("div");
    panel.className = "sql-fields";
    function add(tag: string, text: string, parent: HTMLElement = panel) {
      const el = document.createElement(tag);
      el.textContent = text;
      parent.appendChild(el);
      return el;
    }
    add("strong", db + "." + row.name);
    const label = tableLabel(db, row);
    if (label) add("small", label);
    if (!cols.length) add("small", "暂无可见字段");
    const grid = add("div", "");
    for (const c of cols) {
      add("code", c.name, grid);
      add("span", c.type, grid);
      const desc = fieldLabel(c);
      add("span", desc === "暂无中文注释" ? c.columnComment || "" : desc, grid);
    }
    return panel;
  }
  async function hover(state: EditorState, pos: number) {
    const ref = relations(state, props.database).find(
      (r) => r.start <= pos && r.end >= pos,
    );
    if (!ref) return null;
    const found = await resolve(ref.db, ref.table);
    if (!found) return null;
    const dom = await preview(found.db, found.row);
    return {
      pos: ref.start,
      end: ref.end,
      above: true,
      create: () => ({ dom }),
    };
  }
  return {
    databases,
    resolve,
    columns,
    tableOption,
    localTables,
    columnOption,
    qualified,
    hover,
  };
}
