<script setup>
import { ref } from "vue";
import { state, api, jsonWrite } from "../workspace.js";

const emit = defineEmits(["login"]);
const register = ref(false);
const error = ref("");
const busy = ref(false);

function switchMode(value) {
  register.value = value;
  error.value = "";
}

async function submit(event) {
  busy.value = true;
  error.value = "";
  try {
    const credentials = Object.fromEntries(new FormData(event.currentTarget));
    if (register.value) {
      await jsonWrite("POST", "/api/session/register", credentials);
      switchMode(false);
    }
    await jsonWrite("POST", "/api/session/login", new URLSearchParams(credentials));
    state.csrf = null;
    state.profile = await api("/api/session");
    emit("login");
  } catch (failure) {
    error.value = failure.message;
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <main id="auth" class="auth-layout">
    <div class="auth-card">
      <div class="auth-brand">
        <span class="brand-mark" aria-hidden="true"><span></span><span></span><span></span></span>
        <h1>学业工作台</h1>
      </div>
      <div class="auth-tabs" aria-label="账号操作">
        <button type="button" data-mode="login" :aria-pressed="!register" @click="switchMode(false)">登录</button>
        <button type="button" data-mode="register" :aria-pressed="register" @click="switchMode(true)">注册</button>
      </div>
      <form id="auth-form" @submit.prevent="submit" class="form-stack">
        <label>用户名<input name="username" autocomplete="username" required maxlength="32"></label>
        <label>密码<input name="password" type="password" :autocomplete="register ? 'new-password' : 'current-password'" required maxlength="72"></label>
        <p class="error" id="auth-error" role="alert" :hidden="!error">{{ error }}</p>
        <p class="hint" id="auth-hint" :hidden="!register">用户名可使用字母、数字和下划线，密码至少 8 个字符。</p>
        <button class="primary" id="auth-submit" :disabled="busy">{{ register ? '创建账号' : '登录' }}</button>
      </form>
    </div>
  </main>
</template>
