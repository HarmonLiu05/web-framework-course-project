const $ = (selector, root = document) => root.querySelector(selector);
const view = $("#view");
const dialog = $("#dialog");
const state = {
  profile: null, csrf: null, ai: null, epoch: 0, selectedDay: null,
  chapterCourse: null, knowledgeCourse: null, poll: null, toast: null
};
const kinds = { ASSIGNMENT: "作业", LAB: "实验", EXAM: "考试", OTHER: "其他" };
const chapterStates = { NOT_STARTED: "未学习", IN_PROGRESS: "学习中", COMPLETED: "已完成" };
const indexStates = { UPLOADED: "待索引", INDEXING: "索引中", READY: "可检索", STALE: "待重新索引", FAILED: "索引失败" };
const routes = new Set(["home", "schedule", "courses", "knowledge", "agent", "admin"]);
const adminView = { page: 0, userId: "" };
const weekdays = ["一", "二", "三", "四", "五", "六", "日"];

function h(value) {
  return String(value ?? "").replace(/[&<>"']/g, character =>
    ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[character]);
}

const markdownAssets = $("script[data-markdown-assets]")?.dataset.markdownAssets ?? "/vendor/markdown/";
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
  constructor(status, message) {
    super(message);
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
    throw new RequestError(response.status, data.message || "请求失败，请稍后重试。");
  }
  if (stream) return response;
  const text = await response.text();
  return text ? JSON.parse(text) : undefined;
}

const jsonWrite = (method, path, body) => api(path, { method, body });

function notify(message) {
  const toast = $("#toast");
  toast.textContent = message;
  toast.hidden = false;
  clearTimeout(state.toast);
  state.toast = setTimeout(() => { toast.hidden = true; }, 4800);
}

function errorText(element, message) {
  element.hidden = !message;
  element.textContent = message || "";
}

function modal(title, content, submit, submitLabel = "保存") {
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

$("#dialog-close").onclick = $("#dialog-cancel").onclick = () => dialog.close();

function pageHead(title, description = "", controls = "") {
  return `<header class="page-head">
    <div><h1>${h(title)}</h1>${description ? `<p class="hint">${h(description)}</p>` : ""}</div>
    ${controls ? `<div class="controls">${controls}</div>` : ""}
  </header>`;
}

function panel(title, content, controls = "") {
  return `<section class="panel"><div class="panel-head"><h2>${h(title)}</h2>
    ${controls}</div>${content}</section>`;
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

function showAuth() {
  state.epoch++;
  clearTimeout(state.poll);
  if (dialog.open) dialog.close();
  state.profile = null;
  state.ai = null;
  adminView.page = 0;
  adminView.userId = "";
  state.chapterCourse = state.knowledgeCourse = state.selectedDay = null;
  view.replaceChildren();
  $("#app").hidden = true;
  $("#boot-status").hidden = true;
  $("#auth").hidden = false;
}

let authMode = "login";
const authForm = $("#auth-form");
for (const tab of document.querySelectorAll("[data-mode]")) {
  tab.onclick = () => {
    authMode = tab.dataset.mode;
    for (const button of document.querySelectorAll("[data-mode]")) {
      button.setAttribute("aria-pressed", String(button === tab));
    }
    $("#auth-submit").textContent = authMode === "login" ? "登录" : "创建账号";
    $("#auth-hint").hidden = authMode !== "register";
    authForm.elements.password.autocomplete = authMode === "login" ? "current-password" : "new-password";
    errorText($("#auth-error"));
  };
}

authForm.onsubmit = async event => {
  event.preventDefault();
  const button = $("#auth-submit");
  const error = $("#auth-error");
  errorText(error);
  button.disabled = true;
  try {
    const credentials = Object.fromEntries(new FormData(authForm));
    if (authMode === "register") {
      await jsonWrite("POST", "/api/session/register", credentials);
      $("[data-mode=login]").click();
    }
    await jsonWrite("POST", "/api/session/login", new URLSearchParams(credentials));
    state.csrf = null;
    authForm.reset();
    state.profile = await api("/api/session");
    openApp();
  } catch (failure) {
    errorText(error, failure.message);
  } finally {
    button.disabled = false;
  }
};

function openApp() {
  $("#admin-nav").hidden = !state.profile.admin;
  $("#boot-status").hidden = $("#auth").hidden = true;
  $("#app").hidden = false;
  $("#profile-name").textContent = state.profile.username;
  return render();
}

$("#logout-button").onclick = async () => {
  try {
    await jsonWrite("POST", "/api/session/logout");
    state.csrf = null;
    showAuth();
  } catch (failure) {
    notify(failure.message);
  }
};

$("#settings-button").onclick = () => modal("时区设置", `
  <label>IANA 时区<input name="zoneId" required maxlength="80" value="${h(state.profile.zoneId)}"></label>
  <p class="hint">例如 Asia/Shanghai、Asia/Tokyo 或 Europe/London。</p>`, async data => {
  state.profile = await jsonWrite("PUT", "/api/session/zone", Object.fromEntries(data));
  state.selectedDay = null;
  return render;
});

function navigate(route) {
  if (location.hash === "#" + route) return render();
  location.hash = route;
}

async function render() {
  if (!state.profile) return;
  clearTimeout(state.poll);
  const epoch = ++state.epoch;
  const hash = location.hash.slice(1);
  const route = routes.has(hash) && (hash !== "admin" || state.profile.admin) ? hash : "home";
  for (const link of $("#nav").querySelectorAll("a")) {
    if (link.hash === "#" + route) link.setAttribute("aria-current", "page");
    else link.removeAttribute("aria-current");
  }
  view.onclick = null;
  view.innerHTML = '<p class="hint" role="status">加载中…</p>';
  try {
    switch (route) {
      case "home": await homePage(epoch); break;
      case "schedule": await schedulePage(epoch); break;
      case "courses": await coursesPage(epoch); break;
      case "knowledge": await knowledgePage(epoch); break;
      case "agent": await agentPage(epoch); break;
      case "admin": await adminPage(epoch); break;
    }
  } catch (failure) {
    if (epoch !== state.epoch) return;
    if (failure.status === 401) {
      state.csrf = null;
      showAuth();
    } else {
      view.innerHTML = `<p class="error" role="alert">${h(failure.message)}</p><p><button id="retry-view">重试</button></p>`;
      $("#retry-view").onclick = render;
    }
  }
}

async function adminPage(epoch) {
  const params = new URLSearchParams({ page: adminView.page });
  if (adminView.userId) params.set("userId", adminView.userId);
  const data = await api(`/api/admin?${params}`);
  if (epoch !== state.epoch) return;
  const integer = n => new Intl.NumberFormat("zh-CN").format(n);
  const cost = (amount, currency) => new Intl.NumberFormat("zh-CN", {
    style: "currency", currency, maximumFractionDigits: 8
  }).format(amount);
  const users = data.users.map(user => `<div class="row"><div class="row-body">
    <div class="row-title">${h(user.username)} ${tag(user.online ? "微信运行中" : user.bound ? "已绑定 · 暂停" : "微信未绑定")}</div>
    <p class="hint">最近登录 ${h(user.lastLogin ? displayTime(user.lastLogin) : "暂无记录")} · ${user.customModel ? "个人 API Key" : "平台 API Key"}</p>
    <p class="hint">模型请求 ${integer(user.calls)} 次 · 失败 ${integer(user.failedCalls)} 次</p>
    </div><button data-admin-user="${h(user.id)}" type="button">查看用量</button></div>`).join("");
  const totals = new Map();
  for (const item of data.usage) {
    if (item.estimatedCost == null) continue;
    const key = `${item.currency}:${item.source}`;
    totals.set(key, (totals.get(key) || 0) + Number(item.estimatedCost));
  }
  const sourceName = source => source === "USER_KEY" ? "个人 API Key" : "平台 API Key";
  const amounts = [...totals.entries()].map(([key, amount]) => {
    const [currency, source] = key.split(":");
    return `<p class="hint">${sourceName(source)} ${h(cost(amount, currency))}</p>`;
  }).join("");
  const usage = data.usage.map(item => `<div class="row"><div class="row-body"><div class="row-title">${h(item.model)}</div>
    <p class="hint">${h(item.provider)} · ${sourceName(item.source)} · ${integer(item.calls)} 次请求</p>
    <p class="hint">输入 ${integer(item.inputTokens)} · 输出 ${integer(item.outputTokens)} token${item.unpricedCalls ? ` · ${integer(item.unpricedCalls)} 次未计价` : ""}</p>
    </div>${item.estimatedCost === null ? tag("未计价") : tag(cost(item.estimatedCost, item.currency))}</div>`).join("");
  view.innerHTML = pageHead("管理员", "查看账号、微信连接和 AI API 用量。", '<button id="admin-refresh" type="button">刷新</button>')
    + panel(`用户状态（${integer(data.totalUsers)}）`, `${users || empty("暂无用户。")}
      <div class="controls"><button id="admin-prev" type="button" ${data.page === 0 ? "disabled" : ""}>上一页</button>
      <button id="admin-next" type="button" ${(data.page + 1) * 50 >= data.totalUsers ? "disabled" : ""}>下一页</button></div>`)
    + panel("API 费用估算", `<p class="hint">${adminView.userId ? `账号 ID ${h(adminView.userId)}` : "全站"} · 从开通统计起累计。金额按模型单价估算，实际扣费以服务商账单为准。</p>
      ${amounts}${usage || empty("暂无 API 调用记录。")}` , adminView.userId ? '<button id="admin-all" type="button">查看全站</button>' : "");
  $("#admin-refresh").onclick = render;
  $("#admin-prev").onclick = () => { adminView.page--; render(); };
  $("#admin-next").onclick = () => { adminView.page++; render(); };
  const all = $("#admin-all");
  if (all) all.onclick = () => { adminView.userId = ""; render(); };
  for (const button of view.querySelectorAll("[data-admin-user]")) {
    button.onclick = () => { adminView.userId = button.dataset.adminUser; render(); };
  }
}

async function agentPage(epoch) {
  const status = await api("/api/agent/weixin");
  if (epoch !== state.epoch) return;
  const scan = status.scan;
  const scanning = scan && ["STARTING", "WAITING", "SCANNED", "VERIFY"].includes(scan.phase);
  const scanPath = scan ? `/api/agent/weixin/connect/${encodeURIComponent(scan.id)}` : "";
  const bindControls = scanning ? `<button type="button" id="agent-scan-cancel">取消扫码</button>` :
    `<div class="controls"><button type="button" id="agent-scan" class="primary">${status.bound ? "重新扫码" : "扫码绑定"}</button>
      ${status.bound ? '<button type="button" id="agent-unlink">解除微信绑定</button>' : ""}</div>`;
  const settings = `<label class="check"><input type="checkbox" id="agent-consent" ${status.modelConsent ? "checked" : ""}>
    允许主模型读取当前问题、近期对话、当前微信会话的最近截图、工作区笔记和相关日程。查询文件或课件时，也会发送相关节选。</label>`;
  const model = status.model;
  const providers = { PICPI: "PicPi", DEEPSEEK: "DeepSeek", OPENAI: "OpenAI", DASHSCOPE: "阿里云百炼" };
  const providerOptions = Object.entries(providers).map(([id, name]) =>
    `<option value="${id}" ${model?.provider === id ? "selected" : ""}>${name}</option>`).join("");
  const scanForm = scan ? `<div class="form-stack">
    <p class="hint" role="status">${h(scan.message)}</p>
    ${["WAITING", "SCANNED"].includes(scan.phase) ? `<img class="weixin-qr" src="${h(scanPath)}/qr" width="240" height="240" alt="微信登录绑定二维码">` : ""}
    ${scan.phase === "VERIFY" ? `<form class="form-stack" id="agent-scan-pin">
      <label>手机上显示的验证码<input name="code" type="password" inputmode="numeric" pattern="[0-9]{1,12}" maxlength="12" required></label>
      <button type="submit" class="primary">确认验证码</button></form>` : ""}
  </div>` : "";
  view.innerHTML = pageHead("微信 Agent", "扫码绑定微信机器人并管理连接。",
    `<button type="button" id="agent-refresh">刷新</button>`) +
    panel("微信连接", `<div class="panel-body form-stack">
      <div class="controls">${tag(status.bound ? "已绑定" : "待绑定")}
        ${tag(status.gatewayRunning ? "网关运行中" : "网关未运行")}
        ${tag(status.modelAvailable ? "AI 已配置" : "AI 未配置")}</div>
      ${status.bound ? `<p class="hint">微信指令：本周DDL、文件、读文件 文件名、记住 内容、新对话。</p>` : ""}
      ${settings}${bindControls}${scanForm}
    </div>`) +
    panel("AI 模型配置", `<form class="panel-body form-stack" id="agent-model-form" autocomplete="off">
      <label>模型来源<select name="source">
        <option value="platform">平台自带</option>
        <option value="custom" ${model?.enabled ? "selected" : ""}>用户自定义</option>
      </select></label>
      <fieldset class="agent-model-fields form-stack" id="agent-model-fields" ${model?.enabled ? "" : "hidden disabled"}>
        <label>服务商<select name="provider">${providerOptions}</select></label>
        <label>主模型<input name="model" value="${h(model?.model || "")}" maxlength="160" required></label>
        <label>API Key<input name="apiKey" type="password" autocomplete="new-password" maxlength="1024"
          placeholder="${model ? "留空保留当前服务商的密钥" : "首次配置请输入 API Key"}"></label>
      </fieldset>
      <div class="controls"><button type="submit" class="primary">保存模型配置</button></div>
    </form>`);
  const guard = action => async () => {
    try { await action(); } catch (failure) { notify(failure.message); }
  };
  $("#agent-refresh").onclick = render;
  const modelForm = $("#agent-model-form");
  const modelSource = modelForm.elements.namedItem("source");
  const modelFields = $("#agent-model-fields");
  modelSource.onchange = () => {
    const isPlatform = modelSource.value === "platform";
    modelFields.hidden = isPlatform;
    modelFields.disabled = isPlatform;
  };
  modelForm.onsubmit = event => {
    event.preventDefault();
    return guard(async () => {
      if (modelSource.value === "platform") {
        await jsonWrite("PUT", "/api/agent/weixin/model/platform");
      } else {
        const values = new FormData(modelForm);
        values.delete("source");
        const modelSettings = Object.fromEntries(Array.from(values, ([key, value]) => [key, value.trim()]));
        await jsonWrite("PUT", "/api/agent/weixin/model", modelSettings);
      }
      notify("模型配置已保存。");
      if (epoch === state.epoch) await render();
    })();
  };
  const unlink = $("#agent-unlink");
  if (unlink) {
    unlink.onclick = () => modal("解除微信绑定", "<p>解除后将停止此微信的消息收发。文件和会话仍保存在本机，下次可重新扫码。</p>", async () => {
      await jsonWrite("DELETE", "/api/agent/weixin/binding");
      return render;
    }, "解除绑定");
  }
  if (status.bound) {
    const consent = $("#agent-consent");
    consent.onchange = guard(async () => {
      consent.disabled = true;
      try {
        await jsonWrite("PUT", "/api/agent/weixin/consent", { enabled: consent.checked });
      } catch (failure) {
        consent.checked = status.modelConsent;
        throw failure;
      } finally {
        consent.disabled = false;
      }
    });
  }
  const scanButton = $("#agent-scan");
  if (scanButton) {
    const consent = $("#agent-consent");
    scanButton.onclick = guard(async () => {
      scanButton.disabled = true;
      try {
        await jsonWrite("POST", "/api/agent/weixin/connect", { enabled: consent.checked });
        if (epoch === state.epoch) await render();
      } finally {
        scanButton.disabled = false;
      }
    });
  }
  if (scanning) {
    const cancel = $("#agent-scan-cancel");
    cancel.onclick = guard(async () => {
      await jsonWrite("DELETE", scanPath);
      if (epoch === state.epoch) await render();
    });
    const pinForm = $("#agent-scan-pin");
    if (pinForm) pinForm.onsubmit = event => {
      event.preventDefault();
      const pin = new FormData(pinForm).get("code");
      return guard(async () => {
        await jsonWrite("POST", `${scanPath}/pin`, { code: pin });
        if (epoch === state.epoch) await render();
      })();
    };
    const watch = async () => {
      if (epoch !== state.epoch) return;
      try {
        const latest = await api(scanPath);
        if (epoch !== state.epoch) return;
        if (latest.phase !== scan.phase || latest.message !== scan.message) await render();
        else state.poll = setTimeout(watch, 1200);
      } catch (failure) {
        if (epoch !== state.epoch) return;
        if (failure.status === 404) await render();
        else notify(failure.message);
      }
    };
    state.poll = setTimeout(watch, 1200);
  }
}

function agendaSummary(item, courses) {
  return `<div class="row"><div class="row-body">
    <div class="row-title">${h(item.title)} ${tag(kinds[item.kind], item.kind === "EXAM" ? "exam" : "")}
      ${item.overdue ? tag("逾期", "late") : ""}</div>
    <p class="hint">${h(displayTime(calendarTime(item)))} · ${h(courseName(courses, item.courseId))}
      ${item.location ? " · " + h(item.location) : ""}</p>
  </div></div>`;
}

async function homePage(epoch) {
  const [overview, courses] = await Promise.all([api("/api/overview"), api("/api/courses")]);
  if (epoch !== state.epoch) return;
  const date = new Date(overview.today + "T00:00:00Z");
  const display = new Intl.DateTimeFormat("zh-CN", { dateStyle: "full", timeZone: "UTC" }).format(date);
  view.innerHTML = pageHead("学业概览", display,
    '<a class="button primary" href="#schedule">打开日历</a>') +
    `<div class="columns">
      ${panel("待办与近期截止",
        overview.deadlines.map(item => agendaSummary(item, courses)).join("") || empty("近期没有待办事项。"))}
      ${panel("未来两周考试",
        overview.exams.map(item => agendaSummary(item, courses)).join("") || empty("未来两周没有考试。"))}
    </div>`;
}

function dayKey(date) {
  return date.toISOString().slice(0, 10);
}

function shiftDay(key, offset) {
  const date = new Date(`${key}T00:00:00Z`);
  date.setUTCDate(date.getUTCDate() + offset);
  return dayKey(date);
}

function agendaRow(item, courses, showEdit = true) {
  return `<div class="row">
    <div class="row-body">
      <div class="row-title">${h(item.title)}</div>
      <div class="meta">${tag(kinds[item.kind], item.kind === "EXAM" ? "exam" : "")}
        ${item.overdue ? tag("逾期", "late") : ""}
        ${item.completed ? tag("已完成", "good") : ""}
        <span class="hint">${h(displayTime(calendarTime(item)))} · ${h(courseName(courses, item.courseId))}</span>
      </div>
      <p class="hint">${h(item.source)}${item.location ? " · " + h(item.location) : ""}</p>
      ${item.requirements ? renderMarkdown(item.requirements) : ""}
    </div>
    <div class="row-actions">
      ${item.kind === "EXAM" ? "" : `<button type="button" data-action="complete" data-id="${item.id}">
        ${item.completed ? "取消完成" : "标记完成"}</button>`}
      ${showEdit ? `<button type="button" data-action="edit-item" data-id="${item.id}">编辑</button>` : ""}
      <button type="button" class="danger" data-action="delete-item" data-id="${item.id}">删除</button>
    </div>
  </div>`;
}

function miniCalendar(year, month, today, selected, weekStart, weekEnd, byDay) {
  const firstDate = new Date(Date.UTC(year, month, 1));
  const first = (firstDate.getUTCDay() + 6) % 7;
  const length = new Date(Date.UTC(year, month + 1, 0)).getUTCDate();
  const labels = weekdays.map(day => `<span class="mini-weekday">${day}</span>`).join("");
  const gap = '<span aria-hidden="true"></span>';
  const cells = Array.from({ length }, (_, index) => {
    const key = shiftDay(dayKey(firstDate), index);
    const count = byDay.get(key)?.length ?? 0;
    return `<button class="mini-day${key >= weekStart && key <= weekEnd ? " in-week" : ""}${count ? " has-items" : ""}"
      type="button" data-action="select-day" data-day="${key}" aria-label="${key}，${count} 条事项"
      aria-pressed="${key === selected}"${key === today ? ' aria-current="date"' : ""}>${index + 1}</button>`;
  });
  return `<div class="mini-calendar">${labels}${gap.repeat(first)}${cells.join("")}</div>`;
}

const MIN_EVENT_MINUTES = 34; // 短任务和短课程至少保留一个能放下两行文字的块。

function clockLabel(minutes) {
  const value = Math.max(0, Math.min(24 * 60, Math.round(minutes)));
  return `${String(Math.floor(value / 60)).padStart(2, "0")}:${String(value % 60).padStart(2, "0")}`;
}

function localPoint(value) {
  const [key, time] = value.split("T");
  return { key, time, minute: Number(time.slice(0, 2)) * 60 + Number(time.slice(3)) };
}

function occurrenceEntries(occurrences) {
  return occurrences.flatMap(occurrence => {
    const item = { ...occurrence, id: occurrence.ruleId, kind: "WEEKLY" };
    const start = localPoint(localInput(occurrence.startsAt));
    const end = localPoint(localInput(occurrence.endsAt));
    if (end.key > start.key) {
      const parts = [{ item, key: start.key, time: start.time, minute: start.minute, endMinute: 24 * 60 }];
      if (end.minute > 0) parts.push({ item, key: end.key, time: "00:00", minute: 0, endMinute: end.minute, continued: true });
      return parts;
    }
    return [{ item, key: start.key, time: start.time, minute: start.minute,
      endMinute: Math.max(start.minute + 1, end.minute) }];
  });
}

// 有明确起止时间的日程按真实区间占位；截止时间和考试仍是时间点，但保留可点击的最小高度。
function weekEvents(entries, courses) {
  const sorted = entries.map(entry => {
    const start = entry.minute;
    const end = Math.max(entry.endMinute ?? start + MIN_EVENT_MINUTES, start + 1);
    return { ...entry, start, end, visualEnd: Math.max(end, start + MIN_EVENT_MINUTES) };
  }).sort((left, right) => left.start - right.start || right.end - left.end
    || left.item.title.localeCompare(right.item.title));
  const groups = [];
  let columns = [];
  let groupEnd = -1;
  for (const entry of sorted) {
    if (!groups.length || entry.start >= groupEnd) {
      columns = [];
      groups.push([]);
      groupEnd = entry.start;
    }
    let index = columns.findIndex(end => end <= entry.start);
    if (index === -1) {
      index = columns.length;
      columns.push(0);
    }
    columns[index] = entry.visualEnd;
    groups.at(-1).push({ entry, index });
    groupEnd = Math.max(groupEnd, entry.visualEnd);
  }
  return groups.flatMap(group => {
    const columnCount = Math.max(...group.map(cell => cell.index)) + 1;
    return group.map(({ entry, index }) => {
      const { item, key, minute, time, end } = entry;
      const repeating = item.kind === "WEEKLY";
      const type = repeating ? "每周重复" : kinds[item.kind];
      const course = courseName(courses, item.courseId);
      const period = repeating ? `${time}–${clockLabel(end)}` : time;
      const compact = columnCount > 1;
      const visiblePeriod = repeating && !compact ? period : time;
      const starts = item.kind === "EXAM" || (item.kind === "OTHER" && item.startsAt);
      const timing = repeating ? period : `${time} ${starts ? "开始" : "截止"}`;
      const label = `${timing} · ${type} · ${item.title} · ${course}${
        item.completed ? " · 已完成" : item.overdue ? " · 逾期" : ""}`;
      return `<button type="button" class="week-event ${item.kind.toLowerCase()}${item.completed ? " done" : item.overdue ? " late" : ""}${compact ? " compact" : ""}"
        data-action="${repeating ? "open-weekly" : "open-item"}" data-id="${h(item.id)}"
        ${repeating ? `data-start="${h(item.startsAt)}"` : ""} aria-label="${key} ${h(label)}" title="${h(label)}"
        data-start-hour="${minute / 60}" data-hours="${(entry.visualEnd - minute) / 60}"
        data-column="${index}" data-columns="${columnCount}">
        <span class="week-event-time">${h(visiblePeriod)}</span><span class="week-event-title">${h(item.title)}</span></button>`;
    });
  }).join("");
}

// CSP 不允许内联 style 属性，位置变量在插入 DOM 后通过 CSSOM 设置。
function positionWeekEvents(root) {
  for (const event of root.querySelectorAll(".week-event")) {
    event.style.setProperty("--start-hour", event.dataset.startHour);
    event.style.setProperty("--hours", event.dataset.hours);
    event.style.setProperty("--column", event.dataset.column);
    event.style.setProperty("--columns", event.dataset.columns);
  }
}

async function conflictingEntries(input, excludedId, items, courses) {
  const local = input.kind === "EXAM" ? input.startsAt : input.dueAt;
  if (!local) return [];
  const point = localPoint(local);
  const start = point.minute;
  const end = start + MIN_EVENT_MINUTES;
  const conflicts = [];
  for (const other of items) {
    if (other.id === excludedId || other.kind === "WEEKLY") continue;
    const instant = calendarTime(other);
    if (!instant) continue;
    const otherPoint = localPoint(localInput(instant));
    if (otherPoint.key !== point.key || otherPoint.minute >= end
      || start >= otherPoint.minute + MIN_EVENT_MINUTES) continue;
    conflicts.push({
      title: other.title, type: kinds[other.kind], course: courseName(courses, other.courseId), time: otherPoint.minute,
      period: `${otherPoint.time} ${other.kind === "EXAM" ? "开始" : "截止"}`
    });
  }
  const occurrences = await api(`/api/schedule/weekly/occurrences?from=${shiftDay(point.key, -1)}&through=${point.key}`);
  for (const entry of occurrenceEntries(occurrences)) {
    if (entry.key !== point.key) continue;
    const otherEnd = Math.max(entry.endMinute, entry.minute + MIN_EVENT_MINUTES);
    if (entry.minute >= end || start >= otherEnd) continue;
    conflicts.push({
      title: entry.item.title, type: "每周课程", course: courseName(courses, entry.item.courseId), time: entry.minute,
      period: `${entry.time}–${clockLabel(entry.endMinute)}`
    });
  }
  return conflicts.sort((left, right) => left.time - right.time || left.title.localeCompare(right.title));
}

function confirmOverlap(conflicts) {
  const rows = conflicts.map(conflict => `<li>
    <span class="overlap-period">${h(conflict.period)}</span>
    <span class="overlap-copy"><strong>${h(conflict.title)}</strong><small>${h(conflict.type)} · ${h(conflict.course)}</small></span>
  </li>`).join("");
  return new Promise(resolve => {
    const prompt = document.createElement("dialog");
    prompt.className = "overlap-dialog";
    prompt.setAttribute("aria-labelledby", "overlap-title");
    prompt.innerHTML = `<div class="dialog-head"><h2 id="overlap-title">日程时间重叠</h2>
        <button type="button" class="quiet" data-overlap-cancel aria-label="关闭重叠提示">关闭</button></div>
      <p class="overlap-lead">这个时间与下列日程在日历中重叠。你可以取消后调整时间，或仍然保存并同时显示。</p>
      <ul class="overlap-list">${rows}</ul>
      <div class="actions overlap-actions"><button type="button" data-overlap-cancel>取消操作</button>
        <button type="button" class="primary" data-overlap-confirm>仍然保存并同时显示</button></div>`;
    document.body.append(prompt);
    let settled = false;
    const finish = choice => {
      if (settled) return;
      settled = true;
      prompt.close();
      prompt.remove();
      resolve(choice);
    };
    prompt.addEventListener("cancel", event => {
      event.preventDefault();
      finish(false);
    });
    for (const button of prompt.querySelectorAll("[data-overlap-cancel]")) {
      button.addEventListener("click", () => finish(false));
    }
    prompt.querySelector("[data-overlap-confirm]").addEventListener("click", () => finish(true));
    prompt.showModal();
    prompt.querySelector(".overlap-actions [data-overlap-cancel]").focus();
  });
}

function dayAgenda(days, today, selected, byDay, courses) {
  const format = key => `${Number(key.slice(5, 7))} 月 ${Number(key.slice(8, 10))} 日`;
  const strip = days.map((key, index) => {
    const count = byDay.get(key)?.length ?? 0;
    return `<button type="button" class="day-chip" data-action="select-day" data-day="${key}"
      aria-pressed="${key === selected}" aria-label="${format(key)} 周${weekdays[index]}，${count} 项"${
        key === today ? ' aria-current="date"' : ""}>
      <span>周${weekdays[index]}</span><strong>${Number(key.slice(8, 10))}</strong><small>${count ? `${count} 项` : "—"}</small></button>`;
  }).join("");
  const entries = [...(byDay.get(selected) ?? [])].sort((left, right) => left.minute - right.minute);
  const items = entries.map(({ item, minute, time, endMinute }) => {
    const repeating = item.kind === "WEEKLY";
    const type = repeating ? "每周重复" : kinds[item.kind];
    const course = courseName(courses, item.courseId);
    const period = repeating ? `${time}–${clockLabel(endMinute)}` : time;
    const status = item.completed ? " · 已完成" : item.overdue ? " · 逾期" : "";
    return `<button type="button" class="day-item ${item.kind.toLowerCase()}${item.completed ? " done" : item.overdue ? " late" : ""}"
      data-action="${repeating ? "open-weekly" : "open-item"}" data-id="${h(item.id)}"${
        repeating ? ` data-start="${h(item.startsAt)}"` : ""}
      aria-label="${h(`${period} ${item.title}，${type}，${course}${status}`)}">
      <span class="day-item-time">${h(period)}</span>
      <span class="day-item-body"><strong class="day-item-title">${h(item.title)}</strong>
        <span class="day-item-meta">${h(type)} · ${h(course)}${h(status)}</span></span></button>`;
  }).join("");
  const selectedIndex = days.indexOf(selected);
  return `<div class="day-agenda-mobile">
    <div class="day-strip" aria-label="本周日期">${strip}</div>
    <div class="day-agenda">
      <div class="day-agenda-head"><h3>${format(selected)}${selected === today ? " · 今天" : ` · 周${weekdays[selectedIndex]}`}</h3>
        <span>${entries.length ? `${entries.length} 项安排` : "无安排"}</span></div>
      <div class="day-agenda-list">${items || `<p class="empty">${selected === today ? "今天" : "这天"}没有日程，可切换其他日期查看。</p>`}</div>
    </div></div>`;
}

function weekCalendar(days, today, selected, byDay, courses) {
  const [start] = days;
  const end = days.at(-1);
  const format = key => `${Number(key.slice(5, 7))} 月 ${Number(key.slice(8, 10))} 日`;
  const year = start.slice(0, 4);
  const endYear = end.slice(0, 4);
  const headings = days.map((key, index) => `<div class="week-heading${key === selected ? " selected" : ""}"
    ${key === today ? 'aria-current="date"' : ""}><span class="week-weekday">周${weekdays[index]}${
      key === today ? '<em class="today-label">今天</em>' : ""}</span><strong>${format(key)}</strong></div>`).join("");
  const hours = Array.from({ length: 24 }, (_, hour) => `<span>${String(hour).padStart(2, "0")}:00</span>`).join("");
  const tracks = days.map(key => `<div class="week-track${key === today ? " today" : ""}">
    ${weekEvents(byDay.get(key) ?? [], courses)}</div>`).join("");
  const visible = days.flatMap(key => byDay.get(key) ?? []);
  const tasks = visible.filter(entry => entry.item.kind !== "EXAM" && entry.item.kind !== "WEEKLY");
  const counts = {
    classes: visible.filter(entry => entry.item.kind === "WEEKLY" && !entry.continued).length,
    todos: tasks.filter(entry => !entry.item.completed).length,
    exams: visible.filter(entry => entry.item.kind === "EXAM").length,
    completed: tasks.filter(entry => entry.item.completed).length,
    overdue: tasks.filter(entry => entry.item.overdue && !entry.item.completed).length
  };
  const facts = [];
  if (counts.classes) facts.push(`<span><strong>${counts.classes}</strong> 节课程</span>`);
  if (counts.todos) facts.push(`<span><strong>${counts.todos}</strong> 项待办</span>`);
  if (counts.exams) facts.push(`<span><strong>${counts.exams}</strong> 场考试</span>`);
  if (counts.completed) facts.push(`<span><strong>${counts.completed}</strong> 项已完成</span>`);
  if (counts.overdue) facts.push(`<span class="brief-overdue"><strong>${counts.overdue}</strong> 项逾期</span>`);
  const brief = facts.length ? facts.join('<span class="brief-sep" aria-hidden="true">·</span>') : "本周暂无安排";
  return `<section class="panel week-panel" aria-labelledby="week-range">
    <div class="panel-head"><div class="week-title"><h2 id="week-range">${year} 年 ${format(start)} – ${endYear === year ? "" : `${endYear} 年 `}${format(end)}</h2>
      <p class="week-brief" aria-live="polite">${brief}</p></div>
      <div class="controls calendar-controls">
        <button type="button" data-action="prev-week" aria-label="上一周">‹</button>
        <button type="button" data-action="today">今天</button>
        <button type="button" data-action="next-week" aria-label="下一周">›</button>
      </div>
    </div>
    <div class="week-scroll" tabindex="0" aria-label="周日程时间网格" data-week="${start}">
      <div class="week-grid">
        <div class="week-head"><div class="week-corner"></div>${headings}</div>
        <div class="week-body"><div class="week-hours" aria-hidden="true">${hours}</div>${tracks}</div>
      </div>
    </div>${dayAgenda(days, today, selected, byDay, courses)}
  </section>`;
}

const weeklyDays = ["MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY", "SATURDAY", "SUNDAY"];

function weeklySummary(rule) {
  const weekday = weekdays[weeklyDays.indexOf(rule.day)];
  return `每周${weekday} ${rule.startTime.slice(0, 5)} · ${rule.durationMinutes} 分钟 · ${rule.zoneId}`;
}

function weeklyDetails(rule, occurrence, courses) {
  const { year, month, day } = zonedParts(new Date(), rule.zoneId);
  const stopped = rule.stoppedAt || (rule.lastDate && `${year}-${month}-${day}` > rule.lastDate);
  const reminder = rule.leadMinutes == null ? "未设微信提醒" : !rule.reminderConnected ? "微信提醒已停用"
    : rule.leadMinutes === 0 ? "开始时提醒" : `提前 ${rule.leadMinutes} 分钟提醒`;
  modal(rule.title, `
    ${occurrence ? `<p>${h(displayTime(occurrence.startsAt))} 至 ${h(displayTime(occurrence.endsAt))}</p>` : ""}
    <p>${h(weeklySummary(rule))}</p>
    <p>${h(rule.firstDate)}${rule.lastDate ? ` 至 ${h(rule.lastDate)}` : " 起"} · ${h(courseName(courses, rule.courseId))}</p>
    <p>${h(reminder)}${rule.stoppedAt ? " · 已停止" : ""}</p>
    ${stopped ? "" : '<p class="hint">停止后，未来的日程和未投递的提醒将取消。</p>'}`, async () => {
      if (stopped) return;
      await jsonWrite("POST", `/api/schedule/weekly/${rule.id}/stop`);
      return () => render();
    }, stopped ? "关闭" : "停止重复");
}

async function schedulePage(epoch) {
  const [items, courses, ai, weekly] = await Promise.all([
    api("/api/schedule/items"), api("/api/courses"), api("/api/ai"), api("/api/schedule/weekly")
  ]);
  if (epoch !== state.epoch) return;
  state.ai = ai;
  state.selectedDay ??= localInput(new Date()).slice(0, 10);
  view.innerHTML = pageHead("学业日程", `按周查看课程、截止事项与考试 · 时区 ${state.profile.zoneId}`,
    '<button data-action="manage-weekly">重复日程</button><button data-action="import">导入通知</button>' +
    '<button class="primary" data-action="add-item">新增事项</button>') +
    `<div id="agenda-content" class="schedule-layout">
      <aside class="panel schedule-sidebar" aria-label="月份与筛选">
        <div id="schedule-month"></div>
        <div class="schedule-filters">
          <label>类型<select id="kind-filter">${options([["", "全部类型"], ...Object.entries(kinds), ["WEEKLY", "每周重复"]], "")}</select></label>
          <label>课程<select id="course-filter">${options([["", "全部课程"], ["none", "未关联课程"],
            ...courses.map(course => [course.id, course.name])], "")}</select></label>
        </div>
        <div class="schedule-legend" aria-label="日程类型颜色图例">
          <span class="legend-item"><i class="legend-dot weekly" aria-hidden="true"></i>每周课程</span>
          <span class="legend-item"><i class="legend-dot assignment" aria-hidden="true"></i>作业</span>
          <span class="legend-item"><i class="legend-dot lab" aria-hidden="true"></i>实验</span>
          <span class="legend-item"><i class="legend-dot exam" aria-hidden="true"></i>考试</span>
          <span class="legend-item"><i class="legend-dot other" aria-hidden="true"></i>其他</span>
        </div>
      </aside>
      <div id="schedule-week" class="section-stack"></div>
    </div>`;
  const weekTime = item => (item.kind === "OTHER" && item.startsAt) || calendarTime(item);
  const timed = items.filter(weekTime).map(item => {
    const start = localPoint(localInput(weekTime(item)));
    if (item.kind !== "OTHER" || !item.startsAt || !item.dueAt) return { item, ...start };
    const end = localPoint(localInput(item.dueAt));
    const endMinute = end.key > start.key ? 24 * 60 : end.key === start.key ? end.minute : start.minute;
    return { item, ...start, endMinute };
  });
  let occurrences = [];
  let range;
  let updateVersion = 0;

  const update = async (focusTarget) => {
    const version = ++updateVersion;
    const today = localInput(new Date()).slice(0, 10);
    const kind = $("#kind-filter").value;
    const course = $("#course-filter").value;
    const matches = item => (!kind || kind === item.kind) &&
      (!course || course === (item.courseId == null ? "none" : String(item.courseId)));
    const selected = state.selectedDay;
    const date = new Date(`${selected}T00:00:00Z`);
    const weekStart = shiftDay(selected, -((date.getUTCDay() + 6) % 7));
    const days = Array.from({ length: 7 }, (_, index) => shiftDay(weekStart, index));
    const month = date.getUTCMonth();
    if (weekly.length) {
      const firstOfMonth = dayKey(new Date(Date.UTC(date.getUTCFullYear(), month, 1)));
      const lastOfMonth = dayKey(new Date(Date.UTC(date.getUTCFullYear(), month + 1, 0)));
      const from = firstOfMonth < weekStart ? firstOfMonth : weekStart;
      const through = lastOfMonth > days.at(-1) ? lastOfMonth : days.at(-1);
      // 多取前一天，跨零点的课程才能在次日继续显示剩余时段。
      const query = `from=${shiftDay(from, -1)}&through=${through}`;
      if (range !== query) {
        const found = await api(`/api/schedule/weekly/occurrences?${query}`);
        if (epoch !== state.epoch || version !== updateVersion) return;
        occurrences = found;
        range = query;
      }
    }
    const byDay = new Map();
    const repeated = occurrenceEntries(occurrences);
    for (const entry of [...timed, ...repeated]) {
      if (!matches(entry.item)) continue;
      if (!byDay.has(entry.key)) byDay.set(entry.key, []);
      byDay.get(entry.key).push(entry);
    }
    $("#schedule-month").innerHTML = `<div class="panel-head"><h2>${date.getUTCFullYear()} 年 ${month + 1} 月</h2>
      <div class="controls calendar-controls">
        <button type="button" data-action="prev-month" aria-label="上个月">‹</button>
        <button type="button" data-action="next-month" aria-label="下个月">›</button>
      </div></div>${miniCalendar(date.getUTCFullYear(), month, today, selected, weekStart, days.at(-1), byDay)}`;
    const previous = $(".week-scroll");
    const sameWeek = previous?.dataset.week === weekStart;
    const previousTop = previous?.scrollTop;
    const previousLeft = previous?.scrollLeft;
    const unscheduled = items.filter(item => !weekTime(item) && matches(item));
    const pendingOpen = $(".schedule-pending")?.open;
    const schedule = $("#schedule-week");
    schedule.innerHTML = weekCalendar(days, today, selected, byDay, courses) + (unscheduled.length
      ? `<details class="panel schedule-pending"${pendingOpen ? " open" : ""}><summary>时间待补 · ${unscheduled.length} 项</summary>
        ${unscheduled.map(item => agendaRow(item, courses)).join("")}</details>` : "");
    positionWeekEvents(schedule);
    const scroll = $(".week-scroll");
    if (sameWeek) {
      scroll.scrollTop = previousTop;
      scroll.scrollLeft = previousLeft;
    } else {
      // 跨零点课程在次日的第一段只是上一段的延续，不应把周视图自动滚动到午夜。
      const visible = days.flatMap(key => byDay.get(key) ?? []);
      const starting = visible.filter(entry => !entry.continued);
      const firstMinute = (starting.length ? starting : visible)
        .reduce((earliest, entry) => Math.min(earliest, entry.minute), Infinity);
      const firstHour = Number.isFinite(firstMinute) ? Math.max(0, Math.floor(firstMinute / 60) - 1) : 8;
      scroll.scrollTop = firstHour * $(".week-hours span").offsetHeight;
    }
    if (focusTarget) {
      const mobileDay = focusTarget === "select-day" && window.matchMedia("(max-width: 1280px)").matches;
      const selector = focusTarget === "select-day"
        ? `${mobileDay ? ".day-chip" : ".mini-day"}[data-day="${selected}"]`
        : `[data-action="${focusTarget}"]`;
      $(selector)?.focus({ preventScroll: true });
    }
    if (!sameWeek || focusTarget === "select-day" || focusTarget === "today") {
      const heading = $(".week-heading.selected");
      const viewport = scroll.getBoundingClientRect();
      const bounds = heading.getBoundingClientRect();
      const gutter = $(".week-corner").offsetWidth;
      if (bounds.left < viewport.left + gutter) scroll.scrollLeft += bounds.left - viewport.left - gutter;
      if (bounds.right > viewport.right) scroll.scrollLeft += bounds.right - viewport.right;
    }
  };

  $("#kind-filter").onchange = $("#course-filter").onchange = () => update().catch(failure => notify(failure.message));
  const handleAction = async event => {
    const button = event.target.closest("[data-action]");
    if (!button) return;
    const action = button.dataset.action;
    const item = items.find(entry => entry.id === Number(button.dataset.id));
    try {
      switch (action) {
        case "today":
          state.selectedDay = localInput(new Date()).slice(0, 10);
          await update(action);
          break;
        case "prev-week":
        case "next-week":
          state.selectedDay = shiftDay(state.selectedDay, action === "prev-week" ? -7 : 7);
          await update(action);
          break;
        case "prev-month":
        case "next-month": {
          const direction = action === "prev-month" ? -1 : 1;
          const date = new Date(`${state.selectedDay}T00:00:00Z`);
          date.setUTCMonth(date.getUTCMonth() + direction, 1);
          state.selectedDay = dayKey(date);
          await update(action);
          break;
        }
        case "select-day": state.selectedDay = button.dataset.day; await update(action); break;
        case "manage-weekly":
          modal("重复日程", weekly.length ? `<div class="weekly-rule-list">${weekly.map(rule => `<div class="row">
            <div><strong>${h(rule.title)}</strong><p class="hint">${h(weeklySummary(rule))} · ${rule.lastDate ? `至 ${h(rule.lastDate)}` : "持续重复"}
              ${rule.stoppedAt ? " · 已停止" : ""}</p></div>
            <button type="button" data-action="open-weekly" data-id="${h(rule.id)}">详情</button></div>`).join("")}</div>`
            : empty("暂无重复日程。可在微信 Agent 中添加。"), () => {}, "关闭");
          if ($(".weekly-rule-list")) $(".weekly-rule-list").onclick = handleAction;
          break;
        case "open-weekly": {
          const rule = weekly.find(entry => entry.id === button.dataset.id);
          const occurrence = occurrences.find(entry => entry.ruleId === rule?.id && entry.startsAt === button.dataset.start);
          if (rule) weeklyDetails(rule, occurrence, courses);
          break;
        }
        case "add-item": itemEditor(courses, null, null, items); break;
        case "import": importNotice(courses, items); break;
        case "open-item":
          modal("日程详情", agendaRow(item, courses, false), () => () => itemEditor(courses, item, null, items), "编辑");
          $("#dialog-body .row").onclick = handleAction;
          break;
        case "edit-item": itemEditor(courses, item, null, items); break;
        case "complete":
          button.disabled = true;
          await jsonWrite("PATCH", `/api/schedule/items/${item.id}/completion`, { completed: !item.completed });
          if (dialog.contains(button) && dialog.open) dialog.close();
          await render();
          break;
        case "delete-item":
          if (confirm(`删除「${item.title}」？`)) {
            await jsonWrite("DELETE", `/api/schedule/items/${item.id}`);
            if (dialog.contains(button) && dialog.open) dialog.close();
            await render();
          }
          break;
      }
    } catch (failure) {
      button.disabled = false;
      notify(failure.message);
    }
  };
  view.onclick = handleAction;
  await update();
}

function itemEditor(courses, item, imported, scheduledItems = []) {
  const draft = imported?.draft;
  const guessed = courses.find(course => course.name.trim().toLowerCase() === draft?.courseName?.trim().toLowerCase());
  const courseId = item?.courseId ?? guessed?.id ?? "";
  const currentKind = item?.kind ?? draft?.kind ?? (imported ? "" : "ASSIGNMENT");
  const submissionId = item ? null : crypto.randomUUID();
  const title = item ? "编辑事项" : imported ? "核对提取结果" : "新增事项";
  const missing = draft?.missing ?? [];
  const warning = missing.length ? `<p class="notice">请核对缺失字段：${h(missing.join("、"))}。</p>` : "";
  const candidate = draft?.courseName && !guessed
    ? `<p class="hint">通知中的课程「${h(draft.courseName)}」未匹配已有课程，可以手动选择或暂留空。</p>` : "";
  modal(title, `${warning}${candidate}
    <label>标题<input name="title" required maxlength="200" value="${h(item?.title ?? draft?.title)}"></label>
    <div class="form-row">
      <label>类型<select name="kind" required>${options([["", "请选择"], ...Object.entries(kinds)], currentKind)}</select></label>
      <label>课程<select name="courseId">${options([["", "暂不关联"], ...courses.map(course => [course.id, course.name])], courseId)}</select></label>
    </div>
    <div class="form-row">
      <label>截止时间<input name="dueAt" type="datetime-local" value="${h(item ? localInput(item.dueAt) : draft?.dueAt)}"></label>
      <label>考试开始时间<input name="startsAt" type="datetime-local" value="${h(item ? localInput(item.startsAt) : draft?.startsAt)}"></label>
    </div>
    <p class="hint">时区为 ${h(state.profile.zoneId)}。缺少时间的事项可以保存，在「时间待补」中补充。</p>
    <div class="form-row">
      <label>来源<input name="source" required maxlength="80" value="${h(item?.source ?? imported?.source ?? "手动录入")}"></label>
      <label>地点<input name="location" maxlength="200" value="${h(item?.location ?? draft?.location)}"></label>
    </div>
    <label>要求<textarea name="requirements" maxlength="4000" rows="3">${h(item?.requirements ?? draft?.requirements)}</textarea></label>
  `, async data => {
    const input = Object.fromEntries(data);
    input.courseId = input.courseId ? Number(input.courseId) : null;
    input.startsAt = input.startsAt || null;
    input.dueAt = input.dueAt || null;
    input.submissionId = submissionId;
    const originalTime = item ? localInput(calendarTime(item)) : null;
    const nextTime = input.kind === "EXAM" ? input.startsAt : input.dueAt;
    if (nextTime && nextTime !== originalTime) {
      const conflicts = await conflictingEntries(input, item?.id, scheduledItems, courses);
      if (conflicts.length && !(await confirmOverlap(conflicts))) return false;
    }
    const path = "/api/schedule/items" + (item ? "/" + item.id : "");
    const method = item ? "PUT" : "POST";
    let saved;
    try {
      saved = await jsonWrite(method, path, input);
    } catch (failure) {
      if (item || failure.status !== 409 || !failure.message.includes("已有标题")) throw failure;
      if (!confirm(failure.message)) throw failure;
      saved = await jsonWrite(method, path, { ...input, allowDuplicate: true });
    }
    if (calendarTime(saved)) state.selectedDay = localInput(calendarTime(saved)).slice(0, 10);
    return async () => { notify("事项已保存。"); await render(); };
  }, imported ? "确认并保存" : "保存");
}

function importNotice(courses, scheduledItems = []) {
  if (!state.ai?.available) {
    notify("AI 服务尚未配置。可以通过「新增事项」手动录入通知。");
    return;
  }
  modal("导入学业通知", `
    <label>来源<input name="source" required maxlength="80" placeholder="例如 雨课堂、智慧树、课程群"></label>
    <label>通知文本<textarea name="text" maxlength="12000" rows="5"></textarea></label>
    <label>或选择通知截图<input name="screenshot" type="file" accept="image/png,image/jpeg"></label>
    <p class="hint">每次可导入一段文本或一张 PNG / JPEG 截图，截图最大 5 MB。</p>
    <label class="check"><input type="checkbox" name="consent" value="true" required>
      同意将本次通知发送至 ${h(state.ai.provider)} 提取字段。</label>`, async data => {
    const source = data.get("source");
    const hasText = data.get("text").trim().length > 0;
    const hasImage = data.get("screenshot").size > 0;
    if (hasText === hasImage) throw new Error("请二选一，填写通知文本或上传截图。");
    data.delete("source");
    if (!hasImage) data.delete("screenshot");
    if (!hasText) data.delete("text");
    const draft = await jsonWrite("POST", "/api/schedule/extract", data);
    return () => itemEditor(courses, null, { source, draft }, scheduledItems);
  }, "提取字段");
}

async function coursesPage(epoch) {
  const courses = await api("/api/courses");
  if (epoch !== state.epoch) return;
  const course = courses.find(entry => entry.id === state.chapterCourse) ?? courses[0];
  state.chapterCourse = course?.id ?? null;
  const base = course ? `/api/courses/${course.id}/chapters` : "";
  const chapters = course ? await api(base) : [];
  if (epoch !== state.epoch) return;
  const courseRows = courses.map(entry => `<div class="row">
    <div class="row-body">
      <button class="course-link" data-action="choose-course" data-id="${entry.id}"
        aria-current="${entry.id === course?.id}">${h(entry.name)}</button>
      ${entry.description ? renderMarkdown(entry.description) : ""}
    </div>
    <div class="row-actions">
      <button data-action="edit-course" data-id="${entry.id}">编辑</button>
      <button class="danger" data-action="delete-course" data-id="${entry.id}">删除</button>
    </div>
  </div>`).join("");
  const chapterRows = chapters.map(chapter => `<div class="row">
    <div class="row-body">
      <span class="hint">第 ${chapter.position} 项</span>
      <div class="row-title">${h(chapter.name)}</div>
    </div>
    <div class="row-actions">
      <select class="inline-select" data-chapter="${chapter.id}" aria-label="${h(chapter.name)}的学习状态">
        ${options(Object.entries(chapterStates), chapter.status)}
      </select>
      <button data-action="edit-chapter" data-id="${chapter.id}">编辑</button>
      <button class="danger" data-action="delete-chapter" data-id="${chapter.id}">删除</button>
    </div>
  </div>`).join("");
  view.innerHTML = pageHead("课程与章节", "",
    '<button class="primary" data-action="create-course">新增课程</button>') +
    `<div class="columns">
      ${panel("课程列表", courseRows || empty("还没有课程。请先新增一门课程。"))}
      ${course ? panel(course.name, chapterRows || empty("该课程还没有章节。"),
        '<div class="controls"><button data-action="go-knowledge">查看资料</button><button data-action="create-chapter">新增章节</button></div>') : ""}
    </div>`;

  for (const select of view.querySelectorAll("[data-chapter]")) {
    select.onchange = async () => {
      const chapter = chapters.find(entry => entry.id === Number(select.dataset.chapter));
      select.disabled = true;
      try {
        const changed = await jsonWrite("PATCH", `${base}/${chapter.id}/status`, { status: select.value });
        chapter.status = changed.status;
        notify("章节状态已保存。");
      } catch (failure) {
        select.value = chapter.status;
        notify(failure.message);
      } finally {
        select.disabled = false;
      }
    };
  }

  view.onclick = async event => {
    const button = event.target.closest("[data-action]");
    if (!button) return;
    const id = Number(button.dataset.id);
    const selectedCourse = courses.find(entry => entry.id === id);
    const chapter = chapters.find(entry => entry.id === id);
    try {
      switch (button.dataset.action) {
        case "choose-course": state.chapterCourse = id; await render(); break;
        case "create-course": courseEditor(null); break;
        case "edit-course": courseEditor(selectedCourse); break;
        case "delete-course":
          if (confirm(`删除「${selectedCourse.name}」？该课程的章节和资料会一并删除，日程事项会保留并解除课程关联。`)) {
            await jsonWrite("DELETE", "/api/courses/" + id);
            await render();
          }
          break;
        case "go-knowledge": state.knowledgeCourse = course.id; await navigate("knowledge"); break;
        case "create-chapter": {
          const order = chapters.reduce((max, entry) => Math.max(max, entry.position), 0) + 1;
          chapterEditor(base, null, order);
          break;
        }
        case "edit-chapter": chapterEditor(base, chapter, chapter.position); break;
        case "delete-chapter":
          if (confirm(`删除章节「${chapter.name}」？`)) {
            await jsonWrite("DELETE", base + "/" + chapter.id);
            await render();
          }
          break;
      }
    } catch (failure) {
      notify(failure.message);
    }
  };
}

function courseEditor(course) {
  modal(course ? "编辑课程" : "新增课程", `
    <label>课程名称<input name="name" value="${h(course?.name)}" required maxlength="100"></label>
    <label>课程说明<textarea name="description" rows="3" maxlength="400">${h(course?.description)}</textarea></label>`,
  async data => {
    const stored = await jsonWrite(course ? "PUT" : "POST",
      "/api/courses" + (course ? "/" + course.id : ""), Object.fromEntries(data));
    state.chapterCourse = stored.id;
    return render;
  });
}

function chapterEditor(base, chapter, order) {
  modal(chapter ? "编辑章节" : "新增章节", `
    <label>章节名称<input name="name" required maxlength="160" value="${h(chapter?.name)}"></label>
    <div class="form-row">
      <label>顺序<input name="position" type="number" required min="1" max="2147483647" value="${order}"></label>
      <label>状态<select name="status">${options(Object.entries(chapterStates), chapter?.status ?? "NOT_STARTED")}</select></label>
    </div>`, async data => {
    const input = Object.fromEntries(data);
    input.position = Number(input.position);
    await jsonWrite(chapter ? "PUT" : "POST", base + (chapter ? "/" + chapter.id : ""), input);
    return render;
  });
}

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

async function knowledgePage(epoch) {
  const [courses, { embedding, answer }] = await Promise.all([api("/api/courses"), api("/api/ai/knowledge")]);
  const canAsk = answer.available;
  if (epoch !== state.epoch) return;
  const course = courses.find(entry => entry.id === state.knowledgeCourse) ?? courses[0];
  state.knowledgeCourse = course?.id ?? null;
  if (!course) {
    view.innerHTML = pageHead("课程知识库", "", '<a class="button primary" href="#courses">创建课程</a>') +
      panel("课程资料", empty("先创建课程，再上传该课程的资料。"));
    return;
  }
  const base = `/api/courses/${course.id}/knowledge`;
  let [documents, conversation, threads] = await Promise.all([
    api(base + "/documents"), api(base + "/chat"), api(base + "/chat/threads")
  ]);
  if (epoch !== state.epoch) return;

  view.innerHTML = pageHead("课程知识库", "",
    '<button class="primary" data-action="upload-file">上传资料</button>') +
    `<div class="page-filters">
      <label>课程<select id="knowledge-course">${options(courses.map(entry => [entry.id, entry.name]), course.id)}</select></label>
    </div>
    <div class="knowledge-layout">
      <aside class="knowledge-sidebar">
        ${panel("课程对话", '<div id="course-chat-threads" class="course-chat-threads"></div>', '<button type="button" id="new-course-chat">新对话</button>')}
        ${panel("课程资料", '<div id="document-list" aria-live="polite"></div>')}
      </aside>
      <section class="panel ask-panel course-chat-panel">
        <div class="panel-head"><h2>课程助手</h2><span class="hint">${h(course.name)}</span></div>
        <div id="course-chat-messages" class="course-chat-messages" role="log" aria-label="课程对话"></div>
        <form class="panel-body form-stack course-chat-composer" id="ask-form">
          ${embedding.available ? "" : '<p class="notice">课程知识库的向量服务尚未配置，课件检索暂不可用。</p>'}
          ${answer.available ? `<p class="hint">答疑模型 ${h(answer.model)}</p>` :
            '<p class="notice">请在 <a href="#agent">微信 Agent</a> 配置对话模型。</p>'}
          <label>消息<textarea name="question" required maxlength="2000" rows="2"
            placeholder="例如，UNDO 和 REDO 有什么区别？"></textarea></label>
          ${canAsk ? `<label class="check"><input type="checkbox" name="consent" required>
            同意将消息、近期对话和相关片段发送至 ${h(answer.provider)}，查课件时将检索问题发送至 ${h(embedding.provider)}。</label>` : ""}
          <div class="actions">
            <button type="submit" class="primary" id="send-course-chat" ${canAsk ? "" : "disabled"}>发送</button>
            <button type="button" id="stop-course-chat" hidden>停止生成</button>
          </div>
          <div id="course-chat-status" aria-live="polite"></div>
        </form>
      </section>
    </div>`;
  $("#knowledge-course").onchange = event => { state.knowledgeCourse = Number(event.target.value); render(); };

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
  view.onclick = async event => {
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
}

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

async function start() {
  try {
    state.profile = await api("/api/session");
    await openApp();
  } catch (failure) {
    if (failure.status === 401) showAuth();
    else $("#boot-status").textContent = failure.message;
  }
}

window.addEventListener("hashchange", render);
start();
