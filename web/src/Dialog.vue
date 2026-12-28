<script setup lang="ts">
import { X } from "lucide-vue-next";
import { ref, onMounted, onUnmounted } from "vue";
defineProps<{
  title: string;
  wide?: boolean;
  drawer?: boolean;
  configuration?: boolean;
  busy?: boolean;
  footerTarget?: boolean;
}>();
const emit = defineEmits(["close"]);
const root = ref<HTMLElement>();
const trigger = document.activeElement;
function keydown(e: KeyboardEvent) {
  const box = root.value;
  if (
    !box ||
    e.defaultPrevented ||
    document.querySelector(".el-message-box") ||
    Array.from(document.querySelectorAll(".shade .dialog")).at(-1) !== box
  )
    return;
  if (e.key === "Escape" && !e.isComposing && !e.repeat) {
    e.preventDefault();
    emit("close");
  }
  if (e.key !== "Tab") return;
  const controls = Array.from(
    box.querySelectorAll<HTMLElement>(
      "button, input, select, textarea, a[href], summary, [tabindex]",
    ),
  ).filter(
    (el) =>
      el.tabIndex >= 0 &&
      !el.matches(":disabled") &&
      el.getClientRects().length,
  );
  const first = controls[0],
    last = controls.at(-1);
  if (
    !box.contains(document.activeElement) ||
    document.activeElement === box ||
    document.activeElement === (e.shiftKey ? first : last)
  ) {
    e.preventDefault();
    (e.shiftKey ? last : first)?.focus();
  }
}
onMounted(() => {
  root.value?.focus({ preventScroll: true });
  window.addEventListener("keydown", keydown);
});
onUnmounted(() => {
  window.removeEventListener("keydown", keydown);
  if (
    trigger instanceof HTMLElement &&
    trigger.isConnected &&
    (!document.querySelector(".shade .dialog") ||
      trigger.closest(".shade .dialog"))
  )
    trigger.focus({ preventScroll: true });
});
</script>
<template>
  <div class="shade" @click.self="emit('close')">
    <section
      ref="root"
      role="dialog"
      aria-modal="true"
      tabindex="-1"
      :aria-label="title"
      class="dialog"
      :class="{ wide, configuration, drawer }"
      :aria-busy="busy"
    >
      <div class="head">
        <h2 :title="title">{{ title }}</h2>
        <button
          type="button"
          aria-label="关闭"
          :disabled="busy"
          @click="emit('close')"
        >
          <X />
        </button>
      </div>
      <div class="content"><slot /></div>
      <div
        v-if="$slots.footer || footerTarget"
        class="foot"
        :id="footerTarget ? 'access-footer' : undefined"
      >
        <slot name="footer" />
      </div>
    </section>
  </div>
</template>
