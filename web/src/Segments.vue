<script setup lang="ts">
defineProps<{ label: string }>();

// 方向键只移动焦点，回车或空格确认，避免浏览选项时反复触发请求。
function move(event: KeyboardEvent) {
  if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
  const group = event.currentTarget as HTMLElement;
  const buttons = Array.from(
    group.querySelectorAll<HTMLButtonElement>(
      ":scope > button:enabled[aria-pressed]",
    ),
  );
  const index = buttons.indexOf(event.target as HTMLButtonElement);
  if (index < 0) return;
  const destinations: Record<string, number> = {
    ArrowRight: (index + 1) % buttons.length,
    ArrowLeft: (index + buttons.length - 1) % buttons.length,
    Home: 0,
    End: buttons.length - 1,
  };
  if (Object.hasOwn(destinations, event.key)) {
    event.preventDefault();
    buttons[destinations[event.key]].focus();
  }
}
</script>
<template>
  <div class="segments" role="group" :aria-label="label" @keydown="move">
    <slot />
  </div>
</template>
