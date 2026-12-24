<script lang="scala">
import sbirds.web.parts.LoginCard

// ログインの画面（開発用. DEV_LOGIN=true のとき. 本番は OIDC の IdP の画面になる）
def mounted(): Unit = org.scalajs.dom.document.title = "ログイン - skiwi"
</script>

<template>
  <LoginCard />
</template>
