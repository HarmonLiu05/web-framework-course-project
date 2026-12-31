import { onMounted, onUnmounted, shallowReactive } from "vue";

const $ = (selector, root = document) => root.querySelector(selector);
const state = shallowReactive({
  profile: null, csrf: null, ai: null, epoch: 0, selectedDay: null,
  chapterCourse: null, knowledgeCourse: null, poll: null, toast: null, message: "", route: "home"
});
const kinds = { ASSIGNMENT: "作业", LAB: "实验", EXAM: "考试", OTHER: "其他" };
const chapterStates = { NOT_STARTED: "未学习", IN_PROGRESS: "学习中", COMPLETED: "已完成" };
const indexStates = { UPLOADED: "待索引", INDEXING: "索引中", READY: "可检索", STALE: "待重新索引", FAILED: "索引失败" };
const adminView = { page: 0, userId: "" };
const weekdays = ["一", "二", "三", "四", "五", "六", "日"];

function h(value) {
  return String(value ?? "").replace(/[&<>"']/g, character =>
    ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[character]);
}

const markdownAssets = "/vendor/markdown/";
const markdownScripts = {
  markdownit: "markdown-it-15.2.2.min.js",
  katex: "katex-0.19.4.min.js",
  texmath: "texmath-1.0.0.js"
};
let markdownRenderer;
let markdownLoading;

function createMarkdownRenderer() {
  const renderer = globalThis.markdownit({ html: false, breaks: true }).disable("image");
  const validateLink = renderer.validateLink;
  renderer.validateLink = url => !/^data:/i.test(url) && validateLink(url);
  renderer.use(globalThis.texmath, { delimiters: ["brackets", "dollars"], engine: globalThis.katex });
  for (const name of ["math_inline", "math_inline_double", "math_block", "math_block_eqno"]) {
    const block = name !== "math_inline";
    renderer.renderer.rules[name] = (tokens, index) => {
      const token = tokens[index];
      try {
        const math = globalThis.katex.renderToString(token.content, {
          output: "mathml", displayMode: block, trust: false, maxSize: 12, maxExpand: 500
        });
        return block ? `<div class="markdown-math">${math}</div>` : math;
      } catch {
        return `<code>${h(token.content)}</code>`;
      }
    };
  }
  return renderer;
}

function loadMarkdownScript(file) {
  return new Promise(resolve => {
    const script = document.createElement("script");
    script.src = markdownAssets + file;
    script.onload = script.onerror = () => {
      script.remove();
      resolve();
    };
    document.head.append(script);
  });
}

function loadMarkdownRenderer() {
  if (markdownLoading) return;
  const missing = Object.keys(markdownScripts).filter(name => !globalThis[name]);
  markdownLoading = Promise.all(missing.map(name => loadMarkdownScript(markdownScripts[name])))
    .then(() => {
      if (!Object.keys(markdownScripts).every(name => globalThis[name])) return;
      markdownRenderer = createMarkdownRenderer();
      // Upgrade content in place so an active chat keeps its draft and controls.
      document.querySelectorAll("[data-markdown-pending]").forEach(element => {
        element.innerHTML = markdownRenderer.render(element.textContent);
        element.className = "markdown-content";
        element.removeAttribute("data-markdown-pending");
      });
    })
    .catch(failure => console.warn("Markdown renderer failed to initialize", failure))
    .finally(() => { markdownLoading = null; });
}

function renderMarkdown(value) {
  const text = String(value ?? "");
  if (!text) return "";
  if (!markdownRenderer) {
    loadMarkdownRenderer();
    return `<div class="answer-body" data-markdown-pending>${h(text)}</div>`;
  }
  return `<div class="markdown-content">${markdownRenderer.render(text)}</div>`;
}

class RequestError extends Error {
  constructor(status, message, data = {}) {
    super(message);
    this.code = data.code;
    this.details = data.details;
    this.status = status;
  }
}

async function api(path, { method = "GET", body, signal, stream = false } = {}) {
  const headers = {};
  if (method !== "GET") {
    if (!state.csrf) state.csrf = await api("/api/session/csrf");
    headers[state.csrf.headerName] = state.csrf.token;
  }
  if (body !== undefined && !(body instanceof FormData) && !(body instanceof URLSearchParams)) {
    headers["Content-Type"] = "application/json";
    body = JSON.stringify(body);
  }
  const response = await fetch(path, { method, headers, body, signal, cache: "no-store" });
  if (!response.ok) {
    const data = await response.json().catch(() => ({}));
    if (response.status === 403) state.csrf = null;
    throw new RequestError(response.status, data.message || "请求失败，请稍后重试。", data);
  }
  if (stream) return response;
  const text = await response.text();
  return text ? JSON.parse(text) : undefined;
}

const jsonWrite = (method, path, body) => api(path, { method, body });

function notify(message) {
  state.message = message;
  clearTimeout(state.toast);
  state.toast = setTimeout(() => { state.message = ""; }, 4800);
}

function errorText(element, message) {
  element.hidden = !message;
  element.textContent = message || "";
}

function modal(title, content, submit, submitLabel = "保存") {
  const dialog = $("#dialog");
  $("#dialog-title").textContent = title;
  $("#dialog-body").innerHTML = content;
  const error = $("#dialog-error");
  const button = $("#dialog-submit");
  const form = $("#dialog-form");
  errorText(error);
  button.textContent = submitLabel;
  button.disabled = false;
  form.onsubmit = async event => {
    event.preventDefault();
    button.disabled = true;
    errorText(error);
    try {
      const afterClose = await submit(new FormData(form));
      if (afterClose === false) return;
      dialog.close();
      if (typeof afterClose === "function") await afterClose();
    } catch (failure) {
      if (dialog.open) errorText(error, failure.message);
      else notify(failure.message);
    } finally {
      button.disabled = false;
    }
  };
  if (!dialog.open) dialog.showModal();
}

const empty = message => `<p class="empty">${h(message)}</p>`;
const tag = (value, style = "") => `<span class="tag ${style}">${h(value)}</span>`;
const courseName = (courses, id) => courses.find(course => course.id === id)?.name ?? "未关联课程";

function options(values, selected) {
  return values.map(([value, label]) =>
    `<option value="${h(value)}"${String(value) === String(selected ?? "") ? " selected" : ""}>${h(label)}</option>`
  ).join("");
}

function zonedParts(date, zoneId = state.profile.zoneId) {
  return Object.fromEntries(new Intl.DateTimeFormat("en-CA", {
    timeZone: zoneId, year: "numeric", month: "2-digit", day: "2-digit",
    hour: "2-digit", minute: "2-digit", hourCycle: "h23"
  }).formatToParts(new Date(date)).map(part => [part.type, part.value]));
}

function localInput(date) {
  if (!date) return "";
  const { year, month, day, hour, minute } = zonedParts(date);
  return `${year}-${month}-${day}T${hour}:${minute}`;
}

function displayTime(date) {
  if (!date) return "时间待补";
  const { month, day, hour, minute } = zonedParts(date);
  return `${Number(month)} 月 ${Number(day)} 日 ${hour}:${minute}`;
}

function calendarTime(item) {
  return item.kind === "EXAM" ? item.startsAt : item.dueAt;
}


// A failed request from a previous route must not replace the current page.
export function onPageLoad(load) {
  let active = true;
  onUnmounted(() => { active = false; });
  onMounted(async () => {
    try {
      await load();
    } catch (failure) {
      if (active) throw failure;
    }
  });
}

export function render() {
  clearTimeout(state.poll);
  state.epoch++;
}

export { $, state, kinds, chapterStates, indexStates, adminView, weekdays, h, renderMarkdown, api, jsonWrite, notify, modal, empty, tag, courseName, options, zonedParts, localInput, displayTime, calendarTime };
