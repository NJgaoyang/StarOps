import { ref } from "vue";
import { api, can, cid, query, session } from "./api";
import columnLabels from "./columnLabels.json";
export type Entry = {
  name: string;
  type: string;
  columnComment?: string;
  tableComment?: string;
};
const fields = new Map(Object.entries(columnLabels));
const systemTables = new Map(
  Object.entries({
    fe_memory_usage: "前端节点内存使用情况",
    fe_locks: "前端节点锁信息",
    grants_to_roles: "角色授权记录",
    grants_to_users: "用户授权记录",
    role_edges: "角色授予关系",
    object_dependencies: "对象依赖关系",
  }),
);
export function tableLabel(db: string, table: Entry) {
  return (
    table.tableComment?.trim() ||
    (db === "sys" && systemTables.get(table.name)) ||
    ""
  );
}
export function fieldLabel(col: Entry) {
  const comment = col.columnComment?.trim();
  if (comment && /\p{Script=Han}/u.test(comment)) return comment;
  const key = col.name.replace(/([a-z0-9])([A-Z])/g, "$1_$2").toLowerCase();
  return (
    fields.get(key) ||
    (/\p{Script=Han}/u.test(col.name) ? col.name : "暂无中文注释")
  );
}

type Level = {
  items: Entry[];
  loading?: boolean;
  failed?: boolean;
  partial?: boolean;
};

export function editorCatalog() {
  const grant = session.value?.grants.find((g) => g.clusterId === cid.value);
  const browse =
    can("sql.catalog") &&
    (!grant ||
      ["ALL", "DB"].includes(grant.scopeMode) ||
      session.value?.user.role === "ADMIN");
  const key = (db?: string, table?: string) => JSON.stringify([db, table]);
  const cache = ref(new Map<string, Level>());
  const requests = new Map<string, Promise<Level>>();
  const level = (db?: string, table?: string) =>
    cache.value.get(key(db, table));
  function load(db?: string, table?: string): Promise<Level> {
    if (!browse) return Promise.resolve({ items: [] });
    const id = key(db, table),
      levels = cache.value;
    const existing = requests.get(id);
    if (existing && !levels.get(id)?.failed) return existing;
    levels.set(id, { items: [], loading: true });
    const next = api(
      "desk/catalog" + query({ catalog: "default_catalog", db, table }),
      undefined,
      "GET",
      true,
    )
      .catch(() => ({ items: [], failed: true }))
      .then((response) => {
        levels.set(id, response);
        return response;
      });
    requests.set(id, next);
    return next;
  }
  function reset() {
    requests.clear();
    cache.value = new Map();
    load();
  }
  return { load, level, reset };
}
export type Catalog = ReturnType<typeof editorCatalog>;
