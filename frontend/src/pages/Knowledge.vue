<script setup>
import { shallowRef, nextTick, ref, computed } from "vue";
import { onPageLoad, $, state, indexStates, h, renderMarkdown, api, jsonWrite, notify, modal, render } from "../workspace.js";

import { ArrowUp, BookOpen, ChevronDown, CircleHelp, FileText, FolderOpen, History,
  Lightbulb, ListChecks, MessageSquare, Plus, Search, Sparkles, Upload } from "@lucide/vue";

const library = shallowRef([]);
const history = shallowRef([]);
const activeThread = ref(null);
const busy = ref(false);
const tab = ref("files");
const mobilePanel = ref("chat");
const query = ref("");
const welcome = ref(true);
const expanded = ref(null);
const indexLabels = { UPLOADED: "建立索引", READY: "重新索引", STALE: "重新索引", FAILED: "重试索引" };
const prompts = [
  [ListChecks, "梳理重点", "请梳理这门课的核心知识点，按重要程度列出复习提纲。"],
  [Lightbulb, "举例讲解", "请用一个生活中的例子解释这个概念："],
  [CircleHelp, "生成练习", "请出三道由浅入深的练习题，等我回答后再讲解。"]
];
const matches = text => text.toLowerCase().includes(query.value.trim().toLowerCase());
const files = computed(() => library.value.filter(file => matches(file.name)));
const chats = computed(() => history.value.filter(thread => matches(thread.title)));
const indexed = computed(() => library.value.filter(file => file.state === "READY").length);
function showTab(value) {
  query.value = "";
  tab.value = value;
  mobilePanel.value = "library";
}
function suggest(text) {
  const field = $("#ask-form textarea");
  field.value = field.value ? field.value + "\n" + text : text;
  field.focus();
}
function size(bytes) {
  return bytes >= 1048576 ? (bytes / 1048576).toFixed(1) + " MB" : Math.max(1, Math.ceil(bytes / 1024)) + " KB";
}

function answerMarkup(answer, base) {
  return `${renderMarkdown(answer.answer)}${answer.sufficient ? `
    <div class="citations">
      <h3>引用资料</h3>
      ${answer.citations.map(source => `<details>
        <summary>[${source.number}] ${h(source.documentName)}
          ${source.page ? " · 第 " + source.page + " 页" : ""}
          ${source.section ? " · " + h(source.section) : ""}</summary>
        <blockquote>${renderMarkdown(source.text)}</blockquote>
        <a href="${base}/documents/${source.documentId}/download">下载资料当前版本</a>
      </details>`).join("")}
    </div>` : ""}`;
}

async function courseReplyStream(response, update) {
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
  let buffer = "";
  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) throw new Error("连接已结束，请重试。");
      buffer += value;
      const events = buffer.split(/\r?\n\r?\n/);
      buffer = events.pop();
      for (const event of events) {
        const lines = event.split(/\r?\n/);
        const type = lines.find(line => line.startsWith("event:"))?.slice(6).trim();
        const data = lines.filter(line => line.startsWith("data:")).map(line => line.slice(5).replace(/^ /, "")).join("\n");
        if (type === "reply") return JSON.parse(data);
        if (type === "delta") {
          update(type, JSON.parse(data).text);
          continue;
        }
        const message = data.startsWith('"') ? JSON.parse(data) : data;
        if (type === "progress" || type === "reset") update(type, message);
        if (type === "problem") throw new Error(message);
      }
    }
  } finally {
    await reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}

const info = shallowRef(null);
let handleAction;
function choose(event) {
  state.knowledgeCourse = Number(event.target.value);
  render();
}
const ready = shallowRef(false);
const epoch = state.epoch;
onPageLoad(async () => {
  const [courses, { embedding, answer }] = await Promise.all([api("/api/courses"), api("/api/ai/knowledge")]);
  const canAsk = answer.available;
  if (epoch !== state.epoch) return;
  const course = courses.find(entry => entry.id === state.knowledgeCourse) ?? courses[0];
  state.knowledgeCourse = course?.id ?? null;
  if (!course) {
    ready.value = true;
    return;
  }
  const base = `/api/courses/${course.id}/knowledge`;
  let [documents, conversation, threads] = await Promise.all([
    api(base + "/documents"), api(base + "/chat"), api(base + "/chat/threads")
  ]);
  if (epoch !== state.epoch) return;
  info.value = { courses, course, embedding, answer };
  ready.value = true;
  await nextTick();
  if (epoch !== state.epoch) return;
  const draw = () => { library.value = documents; };
  const refresh = async () => {
    clearTimeout(state.poll);
    try {
      const latest = await api(base + "/documents");
      if (epoch !== state.epoch) return;
      documents = latest;
      draw();
    } catch (failure) {
      if (epoch === state.epoch) notify(failure.message);
    }
    queuePoll();
  };
  const queuePoll = () => {
    if (epoch === state.epoch && documents.some(document => document.state === "INDEXING")) {
      state.poll = setTimeout(refresh, 1800);
    }
  };
  handleAction = async event => {
    const button = event.target.closest("[data-action]");
    if (!button) return;
    const id = Number(button.dataset.id);
    const document = documents.find(entry => entry.id === id);
    try {
      switch (button.dataset.action) {
        case "upload-file":
          fileEditor(base, null, embedding, async () => {
            showTab("files");
            await refresh();
          });
          break;
        case "replace-file": fileEditor(base, document, embedding, refresh); break;
        case "preview-markdown": {
          const preview = await api(`${base}/documents/${id}/markdown`);
          if (epoch !== state.epoch) return;
          modal(document.name,
            `${preview.truncated ? '<p class="hint">预览仅显示资料开头，可下载原文查看完整内容。</p>' : ""}
            <div class="markdown-preview">${renderMarkdown(preview.text)}</div>`, async () => {}, "关闭");
          break;
        }
        case "delete-file":
          if (confirm(`删除「${document.name}」及其索引？`)) {
            await jsonWrite("DELETE", `${base}/documents/${id}`);
            await refresh();
          }
          break;
        case "index-file":
          if (!embedding.available) {
            notify("课程知识库的向量服务尚未配置。");
          } else if (confirm(`将「${document.name}」解析后的文本发送至 ${embedding.provider} 建立索引？`)) {
            button.disabled = true;
            await jsonWrite("POST", `${base}/documents/${id}/index`, { consent: true });
            await refresh();
          }
          break;
      }
    } catch (failure) {
      button.disabled = false;
      notify(failure.message);
    }
  };
  const form = $("#ask-form");
  const submit = $("#send-course-chat");
  const stop = $("#stop-course-chat");
  const startChat = $("#new-course-chat");
  const output = $("#course-chat-status");
  const messages = $("#course-chat-messages");
  const threadList = $("#course-chat-threads");
  let pending = null;
  let changingThread = false;
  const drawConversation = () => {
    let transcript = conversation.turns.map(turn => `
      <article class="course-chat-user"><strong>你</strong>${renderMarkdown(turn.question)}</article>
      <article class="course-chat-assistant"><strong>课程助手</strong>${answerMarkup(turn.reply, base)}</article>
    `).join("");
    if (pending) transcript += `
      <article class="course-chat-user"><strong>你</strong>${renderMarkdown(pending.question)}</article>
      <article class="course-chat-assistant"><strong>课程助手</strong><p id="course-chat-progress" class="hint" role="status">${h(pending.progress)}</p>
        <div id="course-chat-draft" class="answer-body"></div></article>`;
    welcome.value = !transcript;
    messages.innerHTML = transcript;
    nextTick(() => { messages.scrollTop = messages.scrollHeight; });
  };
  const updateComposer = () => {
    submit.disabled = !canAsk || Boolean(pending) || changingThread;
    submit.hidden = Boolean(pending);
    stop.hidden = !pending;
    stop.disabled = !pending?.ready || pending.stopping;
    startChat.disabled = Boolean(pending) || changingThread;
    busy.value = Boolean(pending) || changingThread;
    history.value = threads;
    activeThread.value = conversation.threadId;
  };
  const selectChat = async thread => {
    if (pending || changingThread) return;
    changingThread = true;
    updateComposer();
    try {
      const next = thread
        ? await jsonWrite("PUT", base + "/chat/threads/" + encodeURIComponent(thread))
        : await jsonWrite("POST", base + "/chat/new");
      if (epoch !== state.epoch) return;
      conversation = next;
      mobilePanel.value = "chat";
      form.elements.question.value = "";
      output.replaceChildren();
      drawConversation();
    } catch (failure) {
      if (epoch === state.epoch) notify(failure.message);
    } finally {
      changingThread = false;
      if (epoch === state.epoch) updateComposer();
    }
  };
  startChat.onclick = () => selectChat(null);
  threadList.onclick = event => {
    const thread = event.target.closest("[data-chat-thread]");
    if (!thread) return;
    if (thread.dataset.chatThread === String(conversation.threadId)) mobilePanel.value = "chat";
    else selectChat(thread.dataset.chatThread);
  };
  stop.onclick = async () => {
    const request = pending;
    if (!request || !request.ready || request.stopping) return;
    request.stopping = true;
    updateComposer();
    try {
      await jsonWrite("DELETE", base + "/chat/live/" + encodeURIComponent(request.id));
      request.controller.abort();
    } catch (failure) {
      request.stopping = false;
      notify(failure.message);
      if (epoch === state.epoch) updateComposer();
    }
  };
  form.elements.question.onkeydown = event => {
    if (event.key === "Enter" && !event.shiftKey && !event.isComposing) {
      event.preventDefault();
      if (!submit.disabled) form.requestSubmit(submit);
    }
  };
  form.onsubmit = async event => {
    event.preventDefault();
    if (pending || changingThread || !canAsk) return;
    const data = new FormData(form);
    const question = data.get("question").trim();
    if (!question) return;
    const request = { id: crypto.randomUUID(), controller: new AbortController(), question,
      lastTurn: conversation.turns.at(-1)?.id ?? 0, progress: "正在连接课程助手" };
    pending = request;
    form.elements.question.value = "";
    output.replaceChildren();
    drawConversation();
    updateComposer();
    try {
      const response = await api(base + "/chat/live", {
        method: "POST", stream: true, signal: request.controller.signal,
        body: { question, requestId: request.id, consent: data.has("consent"), threadId: conversation.threadId,
          lastTurn: request.lastTurn }
      });
      request.ready = true;
      if (epoch === state.epoch) updateComposer();
      const next = await courseReplyStream(response, (type, text) => {
        if (epoch !== state.epoch) return;
        const draft = $("#course-chat-draft");
        if (type === "progress") {
          request.progress = text;
          $("#course-chat-progress").textContent = text;
        } else if (type === "reset") {
          draft.replaceChildren();
        } else {
          const stickToBottom = messages.scrollHeight - messages.scrollTop - messages.clientHeight < 40;
          draft.append(document.createTextNode(text));
          if (stickToBottom) messages.scrollTop = messages.scrollHeight;
        }
      });
      if (epoch !== state.epoch) return;
      conversation = next;
      threads = await api(base + "/chat/threads").catch(() => threads);
    } catch (failure) {
      if (epoch !== state.epoch) return;
      if (failure.name === "AbortError" || failure.status === 409) {
        conversation = await api(base + "/chat").catch(() => conversation);
        threads = await api(base + "/chat/threads").catch(() => threads);
      }
      if (epoch !== state.epoch) return;
      const latest = conversation.turns.at(-1);
      if (failure.name === "AbortError" && latest?.question === question && latest.id > request.lastTurn) return;
      if (!form.elements.question.value) form.elements.question.value = question;
      output.innerHTML = failure.name === "AbortError"
        ? '<p class="hint">已停止生成。</p>'
        : `<p class="error" role="alert">${h(failure.message)}</p>`;
    } finally {
      pending = null;
      if (epoch === state.epoch) {
        drawConversation();
        updateComposer();
      }
    }
  };
  draw();
  drawConversation();
  updateComposer();
  queuePoll();
});
function fileEditor(base, document, embedding, refresh) {
  modal(document ? "替换课程资料" : "上传课程资料", `
    ${document ? `<p class="notice">替换「${h(document.name)}」会清理旧索引。</p>` : ""}
    <label>文档<input type="file" name="file" accept=".pdf,.txt,.md,.markdown" required></label>
    <p class="hint">支持文本型 PDF 和 UTF-8 TXT、Markdown。单个文件最大 90 MB。</p>
    ${embedding.available ? `<label class="check"><input type="checkbox" name="indexNow">
      上传后建立索引，同意将解析后的文档文本发送至 ${h(embedding.provider)}。</label>` : ""}`, async data => {
    if (data.get("file")?.size > 90_000_000) throw new Error("课程资料单个文件最大 90 MB。");
    const indexNow = data.has("indexNow");
    data.delete("indexNow");
    const path = base + "/documents" + (document ? "/" + document.id : "");
    const uploaded = await jsonWrite(document ? "PUT" : "POST", path, data);
    return async () => {
      if (indexNow && uploaded.state !== "READY") {
        try {
          await jsonWrite("POST", `${base}/documents/${uploaded.id}/index`, { consent: true });
        } catch (failure) {
          notify("文档已保存。" + failure.message);
        }
      }
      await refresh();
    };
  }, document ? "确认替换" : "上传");
}

</script>

<template>
  <p v-if="!ready" class="hint" role="status">加载中…</p>
  <div v-else class="kb" :data-mobile="mobilePanel" @click="handleAction?.($event)">
    <header class="kb-head">
      <h1>课程知识库</h1>
      <label v-if="info" class="kb-course">
        <BookOpen /><select id="knowledge-course" aria-label="切换课程" :value="info.course.id" @change="choose">
          <option v-for="entry in info.courses" :key="entry.id" :value="entry.id">{{ entry.name }}</option>
        </select><ChevronDown />
      </label>
      <a v-if="info" class="kb-manage" href="#courses">管理课程</a>
      <button v-if="info" class="primary" data-action="upload-file"><Upload />上传资料</button>
    </header>

    <section v-if="!info" class="kb-intro kb-first">
      <img src="../study.svg" alt="">
      <h2>先创建一门课程</h2>
      <p>每门课程都有独立的资料库和对话记录。</p>
      <a class="button primary" href="#courses"><Plus />创建课程</a>
    </section>

    <template v-else>
      <nav class="kb-switch" aria-label="知识库视图">
        <button :aria-pressed="mobilePanel === 'chat'" @click="mobilePanel = 'chat'">课程问答</button>
        <button :aria-pressed="mobilePanel === 'library' && tab === 'files'" @click="showTab('files')">资料 ({{ library.length }})</button>
        <button :aria-pressed="mobilePanel === 'library' && tab === 'history'" @click="showTab('history')">历史对话</button>
      </nav>
      <div class="kb-grid">
        <section class="kb-chat">
          <header>
            <h2><Sparkles />课程助手</h2>
            <button type="button" id="new-course-chat"><Plus />新对话</button>
          </header>
          <div v-show="welcome" class="kb-intro">
            <img src="../study.svg" alt="">
            <h2>今天想学点什么？</h2>
            <p>围绕「{{ info.course.name }}」提问，或从下面开始。</p>
            <div class="kb-prompts">
              <button v-for="[icon, label, text] in prompts" :key="label" type="button" @click="suggest(text)">
                <component :is="icon" />{{ label }}
              </button>
            </div>
          </div>
          <div v-show="!welcome" id="course-chat-messages" class="course-chat-messages" role="log" aria-label="课程对话"></div>
          <form id="ask-form" class="kb-form">
            <div class="kb-box">
              <textarea name="question" aria-label="消息" required maxlength="2000" rows="2" placeholder="输入你的问题，或粘贴一段课件内容…"></textarea>
              <div class="kb-send">
                <span v-if="info.answer.available">{{ info.answer.model }}</span>
                <a v-else href="#agent">配置答疑模型</a>
                <span class="kb-key">Shift + Enter 换行</span>
                <button type="submit" class="primary" id="send-course-chat" :disabled="!info.answer.available" aria-label="发送"><ArrowUp /></button>
                <button type="button" id="stop-course-chat" hidden>停止生成</button>
              </div>
            </div>
            <label v-if="info.answer.available" class="check"><input type="checkbox" name="consent" required>
              同意将消息、近期对话和相关片段发送至 {{ info.answer.provider }}，查课件时将检索问题发送至 {{ info.embedding.provider }}。</label>
            <p v-else>配置模型后即可发送问题，资料管理可以直接使用。</p>
            <div id="course-chat-status" aria-live="polite"></div>
          </form>
        </section>

        <aside class="kb-library">
          <header>
            <button :aria-pressed="tab === 'files'" @click="showTab('files')"><FolderOpen />课程资料 <small>{{ library.length }}</small></button>
            <button :aria-pressed="tab === 'history'" @click="showTab('history')"><History />历史对话</button>
          </header>
          <label class="kb-search">
            <Search /><input type="search" v-model="query" :placeholder="tab === 'files' ? '搜索资料名称' : '搜索对话标题'" aria-label="搜索当前列表">
          </label>
          <div v-show="tab === 'files'" id="document-list" class="kb-list" aria-live="polite">
            <p v-if="!files.length" class="empty">{{ query ? "没有匹配的资料。" : "还没有资料，上传第一份课件吧。" }}</p>
            <article v-for="file in files" :key="file.id">
              <button class="kb-file" :aria-expanded="expanded === file.id" @click="expanded = expanded === file.id ? null : file.id">
                <span class="kb-icon" :class="file.format"><FileText /></span>
                <span class="kb-label"><b :title="file.name">{{ file.name }}</b>
                  <small>{{ size(file.size) }} · <span :class="file.state">{{ indexStates[file.state] }}</span></small>
                </span>
                <ChevronDown />
              </button>
              <div v-if="expanded === file.id" class="kb-tools">
                <p v-if="file.indexError">{{ file.indexError }}</p>
                <button v-if="file.format === 'MARKDOWN'" data-action="preview-markdown" :data-id="file.id">预览</button>
                <a class="button" :href="'/api/courses/' + info.course.id + '/knowledge/documents/' + file.id + '/download'">下载</a>
                <button v-if="indexLabels[file.state]" data-action="index-file" :data-id="file.id">{{ indexLabels[file.state] }}</button>
                <button data-action="replace-file" :data-id="file.id">替换</button>
                <button class="danger" data-action="delete-file" :data-id="file.id">删除</button>
              </div>
            </article>
            <button class="kb-upload" data-action="upload-file"><Plus />添加资料</button>
          </div>
          <div v-show="tab === 'history'" id="course-chat-threads" class="kb-list">
            <p v-if="!chats.length" class="empty">{{ query ? "没有匹配的对话。" : "还没有对话记录。" }}</p>
            <button v-for="thread in chats" :key="thread.id" :data-chat-thread="thread.id" :aria-current="thread.id === activeThread" :disabled="busy">
              <MessageSquare />{{ thread.title }}
            </button>
          </div>
          <footer v-if="tab === 'files'">
            <p v-if="info.embedding.available">{{ indexed }} / {{ library.length }} 份资料可供助手检索</p>
            <p v-else>向量服务未配置，暂时无法检索课件。</p>
            <small>支持 PDF、TXT、Markdown · 单份 ≤ 90 MB</small>
          </footer>
        </aside>
      </div>
    </template>
  </div>
</template>

<style src="../knowledge.css"></style>
