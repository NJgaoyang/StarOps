<script setup lang="ts">
import { computed, inject, onBeforeUnmount, ref, useId, watch } from "vue";
import { confirm } from "./api";
import Dialog from "./Dialog.vue";
const props = withDefaults(
  defineProps<{
    title: string;
    model?: unknown;
    busy?: boolean;
    disabled?: boolean;
    submitLabel?: string;
    cancelLabel?: string;
    wide?: boolean;
    formId?: string;
  }>(),
  { submitLabel: "保存", cancelLabel: "取消" },
);
const emit = defineEmits(["submit", "close"]);
const generatedId = useId();
const id = computed(() => props.formId || "config-" + generatedId);
const { dirty } = inject<any>("app");
const baseline = JSON.stringify(props.model);
const changed = computed(() => JSON.stringify(props.model) !== baseline);
const closing = ref(false);
watch(changed, (value) => (dirty.value = value), { flush: "sync" });
onBeforeUnmount(() => {
  dirty.value = false;
});
async function cancel() {
  if (props.busy || closing.value) return;
  closing.value = true;
  try {
    if (
      changed.value &&
      !(await confirm("尚有未保存的修改，确认放弃？", "放弃修改"))
    )
      return;
    emit("close");
  } finally {
    closing.value = false;
  }
}
</script>
<template>
  <Teleport to="body">
    <Dialog
      :title="title"
      configuration
      :wide="wide"
      :busy="busy"
      @close="cancel"
    >
      <form
        :id="id"
        class="field-stack"
        autocomplete="off"
        @submit.prevent="
          !busy && !disabled && !closing && submitLabel && emit('submit')
        "
      >
        <fieldset class="config-fields" :disabled="busy || closing">
          <slot />
        </fieldset>
      </form>
      <template #footer>
        <slot name="start" />
        <button
          type="button"
          class="btn"
          :disabled="busy || closing"
          @click="cancel"
        >
          {{ cancelLabel }}
        </button>
        <slot name="actions" :form-id="id" />
        <button
          v-if="submitLabel"
          type="submit"
          class="primary"
          :form="id"
          :aria-busy="busy"
          :disabled="busy || disabled || closing"
        >
          {{ busy ? "处理中…" : submitLabel }}
        </button>
      </template>
    </Dialog>
  </Teleport>
</template>
