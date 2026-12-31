<script setup>
import { shallowRef, nextTick } from "vue";
import { onPageLoad, $, state, indexStates, h, renderMarkdown, api, jsonWrite, notify, modal, empty, tag, render } from "../workspace.js";

function documentRow(document, base) {
  const style = document.state === "READY" ? "good" : document.state === "FAILED" ? "late" : "";
  const indexLabel = { UPLOADED: "建立索引", READY: "重新索引", STALE: "重新索引", FAILED: "重试索引" }[document.state];
  const fileSize = Math.max(1, Math.ceil(document.size / 1024));
  return `<div class="row">
    <div class="row-body">
      <div class="row-title">${h(document.name)}</div>
      <div class="meta">${tag(indexStates[document.state], style)}
        <span class="hint">${h(document.format)} · ${fileSize} KB</span>
      </div>
      ${document.indexError ? `<p class="hint">${h(document.indexError)}</p>` : ""}
    </div>
    <div class="row-actions">
      ${indexLabel ? `<button data-action="index-file" data-id="${document.id}">${indexLabel}</button>` : ""}
      ${document.format === "MARKDOWN" ? `<button data-action="preview-markdown" data-id="${document.id}">预览</button>` : ""}
      <a class="button" href="${base}/documents/${document.id}/download">下载</a>
      <button data-action="replace-file" data-id="${document.id}">替换</button>
      <button class="danger" data-action="delete-file" data-id="${document.id}">删除</button>
    </div>
  </div>`;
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
  const draw = () => {
    $("#document-list").innerHTML = documents.map(document => documentRow(document, base)).join("") ||
      empty("还没有资料。支持文本型 PDF、TXT 和 Markdown。");
  };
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
        case "upload-file": fileEditor(base, null, embedding, refresh); break;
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
    messages.innerHTML = transcript || empty("可以问课件内容，也可以接着追问例子、区别或出处。");
    messages.scrollTop = messages.scrollHeight;
  };
  const drawThreads = () => {
    const busy = Boolean(pending) || changingThread;
    threadList.innerHTML = threads.map(thread =>
      `<button type="button" data-chat-thread="${h(thread.id)}" aria-current="${thread.id === conversation.threadId ? "true" : "false"}" ${busy ? "disabled" : ""}>${h(thread.title)}</button>`
    ).join("") || empty("暂无对话记录。");
  };
  const updateComposer = () => {
    submit.disabled = !canAsk || Boolean(pending) || changingThread;
    submit.hidden = Boolean(pending);
    stop.hidden = !pending;
    stop.disabled = !pending?.ready || pending.stopping;
    startChat.disabled = Boolean(pending) || changingThread;
    drawThreads();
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
    if (thread && thread.dataset.chatThread !== conversation.threadId) selectChat(thread.dataset.chatThread);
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
  <template v-else>
    <header class="page-head">
      <div><h1>课程知识库</h1></div>
      <div class="controls">
        <button v-if="info" class="primary" data-action="upload-file" @click="handleAction($event)">上传资料</button>
        <a v-else class="button primary" href="#courses">创建课程</a>
      </div>
    </header>
    <section v-if="!info" class="panel">
      <div class="panel-head"><h2>课程资料</h2></div>
      <p class="empty">先创建课程，再上传该课程的资料。</p>
    </section>
    <template v-else>
      <div class="page-filters">
        <label>课程<select id="knowledge-course" :value="info.course.id" @change="choose">
          <option v-for="entry in info.courses" :key="entry.id" :value="entry.id">{{ entry.name }}</option>
        </select></label>
      </div>
      <div class="knowledge-layout" @click="handleAction($event)">
        <aside class="knowledge-sidebar">
          <section class="panel">
            <div class="panel-head"><h2>课程对话</h2><button type="button" id="new-course-chat">新对话</button></div>
            <div id="course-chat-threads" class="course-chat-threads"></div>
          </section>
          <section class="panel">
            <div class="panel-head"><h2>课程资料</h2></div>
            <div id="document-list" aria-live="polite"></div>
          </section>
        </aside>
      <section class="panel ask-panel course-chat-panel">
        <div class="panel-head"><h2>课程助手</h2><span class="hint">{{ info.course.name }}</span></div>
        <div id="course-chat-messages" class="course-chat-messages" role="log" aria-label="课程对话"></div>
        <form class="panel-body form-stack course-chat-composer" id="ask-form">
          <p v-if="!info.embedding.available" class="notice">课程知识库的向量服务尚未配置，课件检索暂不可用。</p>
          <p v-if="info.answer.available" class="hint">答疑模型 {{ info.answer.model }}</p>
          <p v-else class="notice">请在 <a href="#agent">微信 Agent</a> 配置对话模型。</p>
          <label>消息<textarea name="question" required maxlength="2000" rows="2"
            placeholder="例如，UNDO 和 REDO 有什么区别？"></textarea></label>
          <label v-if="info.answer.available" class="check"><input type="checkbox" name="consent" required>
            同意将消息、近期对话和相关片段发送至 {{ info.answer.provider }}，查课件时将检索问题发送至 {{ info.embedding.provider }}。</label>
          <div class="actions">
            <button type="submit" class="primary" id="send-course-chat" :disabled="!info.answer.available">发送</button>
            <button type="button" id="stop-course-chat" hidden>停止生成</button>
          </div>
          <div id="course-chat-status" aria-live="polite"></div>
        </form>
      </section>
      </div>
    </template>
  </template>
</template>
