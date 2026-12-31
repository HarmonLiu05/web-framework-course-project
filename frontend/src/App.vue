<script setup>
import { ref, onMounted, onUnmounted, onErrorCaptured, watch } from "vue";
import { state, api, jsonWrite, adminView, notify, modal, h, render } from "./workspace.js";
import Auth from "./pages/Auth.vue";
import Home from "./pages/Home.vue";
import Schedule from "./pages/Schedule.vue";
import Courses from "./pages/Courses.vue";
import Knowledge from "./pages/Knowledge.vue";
import Chat from "./pages/Chat.vue";
import { MessageCircle } from "@lucide/vue";
import Agent from "./pages/Agent.vue";
import Admin from "./pages/Admin.vue";

const pages = { home: Home, schedule: Schedule, courses: Courses, knowledge: Knowledge, chat: Chat, agent: Agent, admin: Admin };
const boot = ref("正在加载学业工作台…");
const error = ref("");
const dialog = ref(null);

function route() {
  if (!state.profile) return;
  const hash = location.hash.slice(1);
  state.route = Object.hasOwn(pages, hash) && (hash !== "admin" || state.profile.admin) ? hash : "home";
  render();
}

function showAuth() {
  render();
  dialog.value.close();
  state.csrf = null;
  state.profile = null;
  state.ai = null;
  adminView.page = 0;
  adminView.userId = "";
  state.chapterCourse = state.knowledgeCourse = state.selectedDay = null;
}
watch(() => state.epoch, () => { error.value = ""; });
onErrorCaptured(failure => {
  if (failure.status === 401) showAuth();
  else error.value = failure.message;
  return false;
});

async function logout() {
  try {
    await jsonWrite("POST", "/api/session/logout");
    showAuth();
  } catch (failure) {
    notify(failure.message);
  }
}

function settings() {
  modal("时区设置", `
  <label>IANA 时区<input name="zoneId" required maxlength="80" value="${h(state.profile.zoneId)}"></label>
  <p class="hint">例如 Asia/Shanghai、Asia/Tokyo 或 Europe/London。</p>`, async data => {
    state.profile = await jsonWrite("PUT", "/api/session/zone", Object.fromEntries(data));
    state.selectedDay = null;
    return render;
  });
}

onMounted(async () => {
  window.addEventListener("hashchange", route);
  try {
    state.profile = await api("/api/session");
    route();
    boot.value = "";
  } catch (failure) {
    boot.value = failure.status === 401 ? "" : failure.message;
  }
});
onUnmounted(() => {
  window.removeEventListener("hashchange", route);
  clearTimeout(state.poll);
});
</script>

<template>
  <p v-if="boot" class="initial-status" id="boot-status" role="status">{{ boot }}</p>
  <Auth v-else-if="!state.profile" @login="route" />
  <div id="app" class="app-layout" v-else>
    <aside class="sidebar">
      <a class="brand" href="#home">
        <span class="brand-mark" aria-hidden="true"><span></span><span></span><span></span></span>
        <span>学业工作台</span>
      </a>
      <nav id="nav" aria-label="主导航">
        <a href="#home" :aria-current="state.route === 'home' ? 'page' : null"><span class="nav-mark grid-mark" aria-hidden="true"></span>学业概览</a>
        <a href="#schedule" :aria-current="state.route === 'schedule' ? 'page' : null"><span class="nav-mark calendar-mark" aria-hidden="true"></span>学业日程</a>
        <a href="#knowledge" :aria-current="state.route === 'knowledge' ? 'page' : null"><span class="nav-mark book-mark" aria-hidden="true"></span>课程知识库</a>
        <a href="#chat" :aria-current="state.route === 'chat' ? 'page' : null"><MessageCircle class="nav-chat" :size="16" aria-hidden="true" />AI 对话</a>
        <a href="#agent" :aria-current="state.route === 'agent' ? 'page' : null">微信 Agent</a>
        <a href="#admin" :aria-current="state.route === 'admin' ? 'page' : null" id="admin-nav" :hidden="!state.profile.admin">管理员</a>
      </nav>
      <div class="profile">
        <div class="profile-name" id="profile-name">{{ state.profile.username }}</div>
        <button class="quiet" id="settings-button" @click="settings" type="button">时区设置</button>
        <button class="quiet" id="logout-button" @click="logout" type="button">退出</button>
      </div>
    </aside>
    <main id="view" class="view" tabindex="-1">
      <template v-if="error">
        <p class="error" role="alert">{{ error }}</p>
        <p><button id="retry-view" @click="render">重试</button></p>
      </template>
      <component v-else :is="pages[state.route]" :key="state.epoch" />
    </main>
  </div>
  <dialog ref="dialog" id="dialog" aria-labelledby="dialog-title">
    <div class="dialog-head">
      <h2 id="dialog-title"></h2>
      <button type="button" class="quiet" id="dialog-close" @click="dialog.close()" aria-label="关闭窗口">关闭</button>
    </div>
    <form id="dialog-form" class="form-stack">
      <div id="dialog-body" class="form-stack"></div>
      <p id="dialog-error" class="error" role="alert" hidden></p>
      <div class="actions">
        <button type="button" id="dialog-cancel" @click="dialog.close()">取消</button>
        <button class="primary" id="dialog-submit" type="submit">保存</button>
      </div>
    </form>
  </dialog>
  <div id="toast" class="toast" role="status" :hidden="!state.message">{{ state.message }}</div>
</template>
