<script setup lang="ts">
import { onMounted, onBeforeUnmount, ref } from "vue";
import { EditorState, Prec, StateField } from "@codemirror/state";
import {
  EditorView,
  hoverTooltip,
  keymap,
  lineNumbers,
  Decoration,
  highlightActiveLineGutter,
  placeholder,
} from "@codemirror/view";
import { sql, MySQL } from "@codemirror/lang-sql";
import {
  bracketMatching,
  syntaxTree,
  syntaxHighlighting,
  HighlightStyle,
} from "@codemirror/language";
import { tags } from "@lezer/highlight";
import {
  defaultKeymap,
  history,
  historyKeymap,
  indentWithTab,
} from "@codemirror/commands";
import {
  closeBrackets,
  closeBracketsKeymap,
  autocompletion,
  completionKeymap,
  acceptCompletion,
  setSelectedCompletion,
  startCompletion,
  snippetCompletion,
  type CompletionContext,
  type Completion,
} from "@codemirror/autocomplete";
import { sqlTarget } from "./sqlStatement.mjs";
import { metadata, relations } from "./sqlMetadata";
import type { Catalog } from "./editorCatalog";
const props = defineProps<{
  catalog: Catalog;
  modelValue: string;
  hints: any[];
  database?: string;
}>();
const emit = defineEmits(["update:modelValue", "run", "cursor", "target"]);
const host = ref<HTMLElement>();
let view: EditorView;
const currentStatement = StateField.define({
  create: sqlTarget,
  update(value, tr) {
    return tr.docChanged || tr.selection ? sqlTarget(tr.state) : value;
  },
});
const statementBackground = EditorView.decorations.compute(
  [currentStatement],
  (state) => {
    const { sql, selected, from = 0 } = state.field(currentStatement);
    if (selected || !sql) return Decoration.none;
    const to = from + sql.length;
    const ranges = [];
    const last = state.doc.lineAt(to).number;
    for (let i = state.doc.lineAt(from).number; i <= last; i++) {
      const line = state.doc.line(i);
      const start = Math.max(from, line.from),
        end = Math.min(to, line.to);
      // 同一行还有其他语句时，只给当前语句的文本着色。
      if (
        state.sliceDoc(line.from, start).trim() ||
        state.sliceDoc(end, line.to).trim()
      ) {
        ranges.push(
          Decoration.mark({ class: "cm-currentSql" }).range(start, end),
        );
      } else {
        ranges.push(
          Decoration.line({ class: "cm-currentSql" }).range(line.from),
        );
      }
    }
    return Decoration.set(ranges);
  },
);
const words =
  "SELECT|DISTINCT|FROM|WHERE|LIMIT|OFFSET|UNION ALL|ORDER BY|GROUP BY|HAVING|ASC|DESC|IS NULL|IS NOT NULL|LIKE|AS|IN|NOT|AND|OR|BETWEEN|CASE WHEN|THEN|ELSE|END|TRUE|FALSE|NULL|JOIN|ON".split(
    "|",
  );
const funcs =
  "COUNT SUM AVG MIN MAX ABS ROUND DATE_TRUNC DATE_FORMAT YEAR MONTH DAY NOW CURRENT_DATE IF IFNULL COALESCE LOWER UPPER LENGTH CONCAT SUBSTRING CAST".split(
    " ",
  );
const meta = metadata(props);
async function completions(ctx: CompletionContext) {
  const word = ctx.matchBefore(/[\p{L}\p{N}_]*/u);
  if (!word) return null;
  const before = ctx.state.sliceDoc(0, word.from);
  if (
    /String|Comment/.test(syntaxTree(ctx.state).resolveInner(ctx.pos, -1).name)
  )
    return null;
  const result = (options: Completion[]) =>
    options.length
      ? { from: word.from, options, validFor: /^[\p{L}\p{N}_]*$/u }
      : null;
  if (/\.\s*$/.test(before)) {
    const matches = await meta.qualified(ctx.state, before);
    return result(matches || []);
  }
  const from = /\b(?:from|join)\s+$/i.test(before);
  if (!word.text && !ctx.explicit && !from) return null;
  const options: Completion[] = [];
  for (const name of await meta.databases())
    options.push({
      label: name,
      type: "namespace",
      detail: "数据库",
      boost: from ? 45 : 0,
    });
  for (const row of meta.localTables()) {
    options.push({
      ...meta.tableOption(props.database, row),
      boost: from ? 80 : 10,
    });
  }
  if (!from) {
    const used = new Set<string>();
    for (const ref of relations(ctx.state, props.database)) {
      const found = await meta.resolve(ref.db, ref.table);
      if (!found) continue;
      for (const col of await meta.columns(found.db, found.row.name)) {
        used.add(col.name);
        options.push(meta.columnOption(col, ref.alias || ref.table));
      }
    }
    for (const col of props.hints) {
      if (used.has(col.name)) continue;
      used.add(col.name);
      options.push({ ...meta.columnOption(col, col.object), boost: 3 });
    }
    options.push(
      ...words.map((label) => ({
        label,
        type: "keyword",
        detail: "关键字",
        boost: label === "SELECT" ? 20 : 0,
      })),
    );
    for (const label of funcs)
      options.push(
        snippetCompletion(label + "(#{})", {
          label,
          type: "function",
          detail: "函数",
        }),
      );
    options.push(
      snippetCompletion("SELECT *\nFROM #{}", {
        label: "SELECT * FROM",
        type: "text",
        detail: "查询模板",
      }),
    );
  }
  return result(options);
}
function suggest() {
  view.focus();
  startCompletion(view);
}
function insertIdentifier(name: string) {
  const quoted = "`" + name.replaceAll("`", "``") + "`";
  view.dispatch({
    ...view.state.replaceSelection(quoted),
    scrollIntoView: true,
    userEvent: "input.insert",
  });
  view.focus();
}
defineExpose({ suggest, insertIdentifier });
onMounted(() => {
  view = new EditorView({
    parent: host.value,
    state: EditorState.create({
      doc: props.modelValue,
      extensions: [
        EditorView.contentAttributes.of({
          "aria-label": "只读 SQL",
          spellcheck: "false",
          autocapitalize: "off",
        }),
        placeholder("输入 SQL"),
        lineNumbers(),
        history(),
        highlightActiveLineGutter(),
        bracketMatching(),
        closeBrackets(),
        sql({ dialect: MySQL, upperCaseKeywords: true }),
        currentStatement,
        statementBackground,
        syntaxHighlighting(
          HighlightStyle.define([
            { tag: tags.keyword, color: "var(--blue)", fontWeight: "650" },
            { tag: tags.string, color: "var(--success)" },
            { tag: tags.number, color: "var(--warning)" },
            {
              tag: [tags.operator, tags.function(tags.variableName)],
              color: "#8555c0",
            },
            { tag: tags.comment, color: "var(--muted)" },
          ]),
        ),
        hoverTooltip((editor, pos) => meta.hover(editor.state, pos), {
          hoverTime: 280,
        }),
        autocompletion({
          override: [completions],
          activateOnTypingDelay: 90,
          defaultKeymap: false,
          maxRenderedOptions: 50,
        }),
        Prec.highest(
          keymap.of([
            {
              key: "Mod-Enter",
              run: () => {
                emit("run");
                return true;
              },
            },
            { key: "Tab", run: acceptCompletion },
            ...completionKeymap,
            ...closeBracketsKeymap,
            ...defaultKeymap,
            ...historyKeymap,
            indentWithTab,
          ]),
        ),
        EditorState.transactionFilter.of((tr) =>
          tr.newDoc.length <= 8192 ? tr : [],
        ),
        EditorView.updateListener.of((u) => {
          if (u.docChanged) emit("update:modelValue", u.state.doc.toString());
          if (u.selectionSet || u.docChanged) {
            const range = u.state.selection.main;
            emit("target", u.state.field(currentStatement));
            const pos = range.head,
              line = u.state.doc.lineAt(pos);
            emit("cursor", line.number + " : " + (pos - line.from + 1));
          }
        }),
        EditorView.theme({
          "&": { height: "100%", fontSize: "15px", color: "var(--ink)" },
          "&.cm-focused": { outline: "none" },
          ".cm-scroller": {
            fontFamily:
              "'JetBrains Mono', Consolas, 'Liberation Mono', monospace",
            lineHeight: "1.8",
            overflow: "auto",
          },
          ".cm-content": { padding: "13px 0", caretColor: "var(--blue)" },
          ".cm-line": { padding: "0 16px" },
          ".cm-gutters": {
            background: "var(--bg)",
            borderRight: "1px solid var(--line)",
            color: "var(--muted)",
            fontSize: "13px",
            lineHeight: "27px",
          },
          ".cm-lineNumbers .cm-gutterElement": {
            minWidth: "47px",
            paddingRight: "13px",
          },
          ".cm-activeLineGutter": {
            background: "var(--primary-soft)",
            color: "var(--blue)",
          },
          ".cm-currentSql": { backgroundColor: "#e6f0fc" },
          ".cm-placeholder": { color: "var(--muted)", fontSize: "14px" },
          ".cm-tooltip-autocomplete": {
            background: "white",
            border: "1px solid var(--line)",
            borderRadius: "8px",
            overflow: "visible",
            boxShadow: "var(--floating)",
          },
          ".cm-tooltip-autocomplete ul li": {
            padding: "4px 10px!important",
            fontSize: "14px",
          },
          ".cm-completionDetail": {
            fontSize: "12px",
            opacity: "1",
            fontStyle: "normal",
            marginLeft: "18px",
          },
          ".cm-tooltip-autocomplete ul li[aria-selected]": {
            background: "var(--primary-soft)",
            color: "var(--blue)",
          },
        }),
      ],
    }),
  });
  emit("target", view.state.field(currentStatement));
  view.focus();
});
onBeforeUnmount(() => view?.destroy());
function hoverOption(event: MouseEvent) {
  const item = (event.target as HTMLElement).closest<HTMLElement>(
    ".cm-tooltip-autocomplete li[role=option]",
  );
  if (!item || item.getAttribute("aria-selected") === "true") return;
  const index = Number(item.id.split("-").pop());
  if (Number.isInteger(index))
    view.dispatch({ effects: setSelectedCompletion(index) });
}
</script>
<template>
  <div ref="host" class="codebox" @mouseover="hoverOption"></div>
</template>
<style>
.codebox .cm-content::selection,
.codebox .cm-content *::selection {
  background: #244ba8;
  color: #fff;
}
.codebox .cm-tooltip:has(.sql-fields) {
  border-radius: 10px;
  border: 1px solid var(--line);
  background: white;
  box-shadow: var(--floating);
  padding: 0;
}
.codebox .sql-fields {
  min-width: min(292px, 70vw);
  max-width: min(480px, 85vw);
  padding: 12px 14px;
  font: 13px/1.6 system-ui;
  color: var(--ink);
  overflow-wrap: anywhere;
}
.codebox .sql-fields small {
  display: block;
}
.codebox .sql-fields > div {
  margin-top: 6px;
  display: grid;
  grid-template-columns: minmax(74px, 1fr) auto minmax(0, 1fr);
  gap: 4px 12px;
  max-height: min(36vh, 250px);
  overflow: auto;
}
.codebox .sql-fields code {
  color: var(--blue);
}
.codebox .sql-fields span {
  color: var(--muted);
  font-size: 12px;
}
.codebox .cm-tooltip.cm-completionInfo {
  max-width: min(480px, 80vw);
}
</style>
