import { defineAsyncComponent, h } from "vue";

// 登录和普通列表无需加载绘图库或 SQL 编辑器。
const feedback = {
  loadingComponent: () =>
    h("div", { class: "empty", role: "status" }, "正在加载…"),
  errorComponent: () =>
    h(
      "div",
      { class: "note warn", role: "alert" },
      "组件加载失败，请刷新页面重试。",
    ),
  delay: 250,
};
export const Chart = defineAsyncComponent({
  ...feedback,
  loader: () => import("./Chart.vue"),
});
export const SqlCode = defineAsyncComponent({
  ...feedback,
  loader: () => import("./SqlCode.vue"),
});
