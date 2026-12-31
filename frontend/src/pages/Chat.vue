<script setup>
import { ref, computed, nextTick, onUnmounted, reactive } from "vue";
import { ArrowUp, Plus, Square, Trash2, Sparkles, MessageCircle, History } from "@lucide/vue";
import { api, notify, onPageLoad, renderMarkdown } from "../workspace.js";
import { readChatStream } from "../chatStream.js";

const models = ref([]), model = ref(""), conversations = ref([]), messages = ref([]);
const current = ref(""), older = ref(null), more = ref(null), draft = ref(""), problem = ref("");
const loading = ref(true), sending = ref(false), stopping = ref(false), showHistory = ref(false);
const feed = ref(null), editor = ref(null);
const last = computed(() => messages.value.at(-1));
const active = computed(() => ["pending", "generating"].includes(last.value?.status));
const busy = computed(() => sending.value || loading.value || active.value);
const title = computed(() => conversations.value.find(item => item.conversationId === current.value)?.title || "新对话");
const abort = new AbortController();
let poll, retry;
const prompts = [
  ["理解概念", "用一个生活中的例子，解释数据库索引的工作原理。"],
  ["安排复习", "帮我制定一份七天复习计划，先问我考试范围和每天可用的时间。"],
  ["练习表达", "帮我模拟一次课程答辩，每次只问一个问题，等我回答后再点评。"]
];

onUnmounted(() => {
  clearTimeout(poll);
  abort.abort();
});

onPageLoad(async () => {
  const [result] = await Promise.all([api("/api/models"), list()]);
  models.value = result.data;
  await open(conversations.value[0]);
});

async function list(cursor) {
  const { data } = await api("/api/conversations" + (cursor ? "?cursor=" + encodeURIComponent(cursor) : ""));
  const items = cursor ? [...conversations.value, ...data.items] : data.items;
  conversations.value = [...new Map(items.map(item => [item.conversationId, item])).values()];
  more.value = data.nextCursor;
}

async function bottom() {
  await nextTick();
  if (feed.value) feed.value.scrollTop = feed.value.scrollHeight;
}

async function history(cursor) {
  const id = current.value;
  const { data } = await api("/api/conversations/" + id + "/messages" +
    (cursor ? "?cursor=" + encodeURIComponent(cursor) : ""), { signal: abort.signal });
  if (current.value !== id) return;
  const height = feed.value?.scrollHeight;
  messages.value = cursor ? [...data.messages, ...messages.value] : data.messages;
  older.value = data.nextCursor;
  if (cursor) {
    await nextTick();
    if (feed.value) feed.value.scrollTop += feed.value.scrollHeight - height;
  } else {
    await bottom();
  }
  if (active.value && !abort.signal.aborted) {
    poll = setTimeout(() => history().catch(failure => {
      if (!abort.signal.aborted) {
        problem.value = failure.message;
        if (last.value) last.value.status = "unknown";
        stopping.value = false;
      }
    }), 1200);
  } else stopping.value = false;
}

async function earlier() {
  loading.value = true;
  try {
    await history(older.value);
  } finally {
    loading.value = false;
  }
}

async function open(item) {
  clearTimeout(poll);
  loading.value = true;
  showHistory.value = false;
  current.value = item?.conversationId || "";
  model.value = (models.value.find(m => m.id === item?.model) || models.value.find(m => m.default))?.id || "";
  messages.value = [];
  draft.value = problem.value = "";
  older.value = retry = null;
  try {
    if (item) await history();
  } finally {
    loading.value = false;
  }
}

async function remove() {
  if (!confirm("删除这段对话及其全部消息？")) return;
  loading.value = true;
  try {
    await api("/api/conversations/" + current.value, { method: "DELETE" });
    await list();
    await open();
  } finally {
    loading.value = false;
  }
}

function suggest(text) {
  draft.value = text;
  editor.value?.focus();
}

async function send() {
  const content = draft.value;
  if (busy.value || !model.value || !content.trim()) return;
  if ([...content].length > 10000) {
    problem.value = "每条消息最多 10,000 个字符。";
    return;
  }
  const body = {
    conversationId: current.value || null, parentMessageId: last.value?.messageId,
    model: model.value, content
  };
  const key = JSON.stringify(body);
  if (retry?.key !== key) retry = { key, id: crypto.randomUUID() };
  body.clientMessageId = retry.id;
  sending.value = true;
  draft.value = problem.value = "";
  const question = reactive({ role: "user", content });
  const answer = reactive({ role: "assistant", content: "", status: "pending" });
  messages.value.push(question, answer);
  bottom();
  try {
    const response = await api("/api/chat/stream", { method: "POST", body, signal: abort.signal, stream: true });
    await readChatStream(response, (event, data) => {
      const node = feed.value;
      const follow = node && node.scrollHeight - node.scrollTop - node.clientHeight < 72;
      if (event === "start") {
        retry = null;
        current.value = data.conversationId;
        question.messageId = data.userMessageId;
        Object.assign(answer, { messageId: data.assistantMessageId, runId: data.runId, status: "generating" });
      } else if (event === "delta") answer.content += data.content;
      else if (event === "done") {
        answer.status = data.status;
        if (data.finishReason === "length") problem.value = "回答已达到长度上限，可以继续追问。";
      } else if (event === "error") {
        answer.status = "failed";
        problem.value = data.message;
      }
      if (follow) bottom();
    });
  } catch (failure) {
    if (abort.signal.aborted) return;
    if (failure.status === 401) throw failure;
    problem.value = failure.status ? failure.message : "连接中断，请检查记录后重试。";
    if (!answer.runId) {
      messages.value.splice(-2);
      if (failure.code === "DUPLICATE_REQUEST") current.value = failure.details.conversationId;
      else draft.value = content;
    }
    if (current.value && (answer.runId || failure.status === 409)) await history();
  } finally {
    sending.value = stopping.value = false;
    if (!abort.signal.aborted) list().catch(() => notify("会话列表未能刷新。"));
  }
}

async function stop() {
  stopping.value = true;
  try {
    await api("/api/chat/runs/" + last.value.runId + "/stop", { method: "POST" });
  } catch (failure) {
    stopping.value = false;
    problem.value = failure.message;
  }
}
</script>

<template>
  <section class="chat">
    <aside :class="{ visible: showHistory }">
      <button class="primary" :disabled="busy" @click="open()"><Plus :size="18" />新对话</button>
      <h2>历史对话</h2>
      <div class="threads">
        <p class="hint" v-if="!loading && !conversations.length">发送第一条消息后，对话会保存在这里。</p>
        <button v-for="item in conversations" :key="item.conversationId" :aria-current="item.conversationId === current"
          :disabled="busy" :title="item.title" @click="open(item)">
          <MessageCircle :size="16" /><span>{{ item.title }}</span>
        </button>
        <button v-if="more" :disabled="busy" @click="list(more)">更多对话</button>
      </div>
    </aside>
    <div class="room">
      <header>
        <button class="mobile quiet" aria-label="历史对话" @click="showHistory = !showHistory"><History :size="20" /></button>
        <h1>{{ title }}</h1>
        <button class="mobile quiet" aria-label="新对话" :disabled="busy" @click="open()"><Plus :size="20" /></button>
        <button class="quiet danger" v-if="current" aria-label="删除对话" :disabled="busy" @click="remove"><Trash2 :size="17" /></button>
      </header>
      <div class="feed" ref="feed" role="log" aria-label="对话消息">
        <button class="quiet earlier" v-if="older" :disabled="busy" @click="earlier">加载更早的消息</button>
        <div class="welcome" v-if="!messages.length && !loading">
          <Sparkles :size="36" />
          <h2>今天想学点什么？</h2>
          <p class="hint">可以随时追问。对话只使用本会话的内容，不读取课程资料。</p>
          <div class="prompts" v-if="models.length">
            <button v-for="[name,text] of prompts" :key="name" @click="suggest(text)">{{ name }}</button>
          </div>
        </div>
        <article v-for="(message, index) in messages" :key="message.messageId || index" :class="message.role">
          <p v-if="message.role === 'user'">{{ message.content }}</p>
          <template v-else>
            <strong><Sparkles :size="16" /> AI 助手</strong>
            <div v-html="renderMarkdown(message.content)"></div>
            <small v-if="message.status !== 'completed'">
              {{ ({ stopped: '已停止', failed: '生成失败', unknown: '请重新打开对话确认进度' })[message.status] || (stopping ? '正在停止…' : '正在生成…') }}
            </small>
          </template>
        </article>
      </div>
      <footer>
        <p v-if="problem" role="alert" class="error">{{ problem }}</p>
        <p v-if="!loading && !models.length" class="notice">暂无可用模型。请先在 <a href="#agent">微信 Agent</a> 中配置个人模型。</p>
        <form v-else @submit.prevent="send">
          <textarea v-model="draft" ref="editor" aria-label="输入消息" placeholder="输入问题，Shift + Enter 换行" rows="2"
            :disabled="busy" @keydown.enter.exact="!$event.isComposing && ($event.preventDefault(), send())"></textarea>
          <div class="actions">
            <select aria-label="选择模型" v-model="model" :disabled="busy">
              <option v-for="m in models" :key="m.id" :value="m.id">{{ m.name }} · {{ m.id === 'personal' ? '个人' : '平台' }}</option>
            </select>
            <button v-if="active" :disabled="stopping || !last.runId" type="button" @click="stop"><Square :size="14" />停止生成</button>
            <button v-else class="primary" type="submit" :disabled="busy || !draft.trim()"><ArrowUp :size="17" />发送</button>
          </div>
        </form>
      </footer>
    </div>
  </section>
</template>

<style scoped>
.chat {
  height: max(530px, calc(100dvh - 5.5rem)); display: grid; grid-template-columns: clamp(185px, 19vw, 265px) minmax(0, 1fr);
  border: 1px solid var(--line); background: white; border-radius: 18px; overflow: hidden; position: relative;
}
aside, .room { display: flex; flex-direction: column; min-height: 0; min-width: 0; }
aside { background: #f9fbfc; padding: 1.1rem .8rem; border-right: 1px solid var(--line); }
aside h2 { font-size: .8rem; color: var(--muted); margin: 1.6rem .6rem .6rem; }
button, strong, header { display: flex; gap: .45rem; align-items: center; }
button { justify-content: center; }
svg { flex-shrink: 0; }
.threads, .feed { overflow-y: auto; overscroll-behavior: contain; }
.threads button { background: transparent; border: none; font-size: .89rem; width: 100%; justify-content: start; margin-bottom: .3rem; }
.threads button[aria-current=true], .threads button:hover { background: var(--accent-light); color: var(--accent-strong); }
.threads span, h1 { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
header { border-bottom: 1px solid var(--line); padding: .75rem 1rem; min-height: 64px; }
h1 { font-size: 1.04rem; margin-right: auto; letter-spacing: 0; }
.feed { flex: 1; padding: 1rem clamp(1rem, 4vw, 3rem); }
.welcome { text-align: center; padding: 0 .25rem; margin: auto; color: var(--accent); }
.feed:has(.welcome) { display: flex; }
.welcome h2 { font-size: clamp(1.25rem, 2.5vw, 1.8rem); color: var(--ink); margin: .7rem 0 .45rem; }
.prompts { display: flex; gap: .5rem; flex-wrap: wrap; justify-content: center; margin-top: 1.35rem; }
.prompts button { font-size: .85rem; color: var(--accent-strong); border-radius: 24px; }
.earlier { margin: auto; color: var(--accent); }
article { max-width: 740px; margin: .65rem auto 1.65rem; line-height: 1.65; overflow-wrap: anywhere; }
.user p { width: fit-content; max-width: 88%; margin-left: auto; padding: .65rem 1rem; background: var(--accent-light); white-space: pre-wrap; border-radius: 16px 16px 4px 16px; }
strong { color: var(--accent); font-size: .88rem; margin-bottom: .45rem; }
footer { padding: .65rem clamp(.75rem, 3vw, 2rem) 1.25rem; width: min(100%, 820px); align-self: center; }
form { border: 1px solid #c3d4da; border-radius: 16px; padding: .55rem; box-shadow: 0 5px 18px #10233709; }
form:focus-within { border-color: var(--accent); }
textarea { resize: none; min-height: 3.5rem; border: none; padding: .3rem .5rem; outline: none; line-height: 1.55; }
select { width: auto; max-width: 54%; font-size: .82rem; border: none; background: var(--canvas); margin-right: auto; }
.actions button { font-size: .88rem; }
.error { margin-bottom: .5rem; }
.mobile { display: none; }
@media (max-width: 900px) {
  .chat { grid-template-columns: minmax(0, 1fr); }
  aside { display: none; }
  aside.visible { position: absolute; inset: 64px 0 0; display: flex; z-index: 1; }
  .mobile { display: flex; }
  header { padding: .5rem; gap: .1rem; }
  header button { padding: .45rem; }
}
@media (max-width: 670px) {
  .chat { height: max(490px, calc(100dvh - 12.5rem)); }
  .prompts { gap: .3rem; }
  .prompts button { padding: .35rem .55rem; font-size: .8rem; }
  footer { padding: .5rem; }
}
</style>
