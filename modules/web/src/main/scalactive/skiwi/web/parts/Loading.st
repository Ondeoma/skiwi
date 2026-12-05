<script lang="scala">
// 読み込み中の表示（くるくる回る印と文言）. すぐ終わるときにちらつかないよう、少し待ってから現れる.
// full: 画面の中央に出す（セッションの確認中など）. 省略すると、置いた場所に小さく出す.
case class Props(label: String = "読み込んでいます…", full: Boolean = false)
</script>

<template>
  <div :class='if (props.full) "loading full" else "loading"' role="status" aria-live="polite" data-testid="loading">
    <span class="spinner" aria-hidden="true"></span>
    <span class="label">{{ props.label }}</span>
  </div>
</template>

<style scoped>
.loading { display: flex; align-items: center; justify-content: center; gap: .6rem; padding: 1.5rem 1rem; color: var(--muted); font-size: .85rem;
  opacity: 0; animation: loading-in .2s ease .25s forwards; }
.loading.full { min-height: 60vh; flex-direction: column; font-size: .9rem; }
.spinner { width: 18px; height: 18px; border: 2px solid var(--line); border-top-color: var(--accent); border-radius: 50%; animation: loading-spin .8s linear infinite; }
.full .spinner { width: 32px; height: 32px; border-width: 3px; }
@keyframes loading-in { to { opacity: 1; } }
@keyframes loading-spin { to { transform: rotate(360deg); } }
@media (prefers-reduced-motion: reduce) { .spinner { animation-duration: 2.4s; } }
</style>
