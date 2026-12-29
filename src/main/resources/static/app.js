const $ = (selector, root = document) => root.querySelector(selector);
const view = $("#view");
const dialog = $("#dialog");
const state = {
  profile: null, csrf: null, ai: null, epoch: 0, selectedDay: null,
  chapterCourse: null, knowledgeCourse: null, poll: null, toast: null,
  knowledgeWrites: new Map(), closeKnowledgeEditor: null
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

function modal(title, content, submit, submitLabel = "保存", isCurrent = () => true) {
  $("#dialog-title").textContent = title;
  $("#dialog-body").innerHTML = content;
  const error = $("#dialog-error");
  const button = $("#dialog-submit");
  const form = $("#dialog-form");
  errorText(error);
  button.textContent = submitLabel;
  button.disabled = false;
  const ownsDialog = () => form.onsubmit === onSubmit;
  const close = () => {
    if (ownsDialog() && dialog.open) dialog.close();
  };
  const onSubmit = async event => {
    event.preventDefault();
    button.disabled = true;
    errorText(error);
    try {
      const afterClose = await submit(new FormData(form));
      if (isCurrent()) close();
      if (typeof afterClose === "function") await afterClose();
    } catch (failure) {
      if (isCurrent()) {
        if (ownsDialog() && dialog.open) errorText(error, failure.message);
        else notify(failure.message);
      }
    } finally {
      if (ownsDialog() && isCurrent()) button.disabled = false;
    }
  };
  form.onsubmit = onSubmit;
  if (!dialog.open) dialog.showModal();
  return close;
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

function zonedParts(date) {
  return Object.fromEntries(new Intl.DateTimeFormat("en-CA", {
    timeZone: state.profile.zoneId, year: "numeric", month: "2-digit", day: "2-digit",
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
  closeKnowledgeEditor();
  if (dialog.open) dialog.close();
  state.profile = null;
  state.ai = null;
  state.knowledgeWrites = new Map();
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
  closeKnowledgeEditor();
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
    允许 AI 使用当前问题、近期对话、工作区笔记和相关日程。提出相应请求时，AI 也会接收选中的文件节选、课程资料节选或通知截图。</label>`;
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
        <label>对话模型<input name="model" value="${h(model?.model || "")}" maxlength="160" required></label>
        <label>多模态模型（可选）<input name="visionModel" value="${h(model?.visionModel || "")}" placeholder="留空时使用对话模型" maxlength="160"></label>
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
      ${item.requirements ? `<p>${h(item.requirements)}</p>` : ""}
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

// Items are time points. Reserve enough space for each label when assigning columns.
function weekEvents(entries, courses) {
  const sorted = [...entries].sort((left, right) => left.minute - right.minute);
  let columns = [];
  const groups = [];
  let groupEnd = -1;
  for (const entry of sorted) {
    if (entry.minute >= groupEnd) {
      columns = [];
      groups.push(columns);
    }
    let index = columns.findIndex(column => column.at(-1).minute + 34 <= entry.minute);
    if (index === -1) index = columns.push([]) - 1;
    columns[index].push(entry);
    groupEnd = entry.minute + 34;
  }
  return groups.flatMap(group => group.flatMap((column, index) => column.map(({ item, key, minute, time }) => {
    const type = kinds[item.kind];
    const course = courseName(courses, item.courseId);
    const label = `${time} ${item.kind === "EXAM" ? "开始" : "截止"} · ${type} · ${item.title} · ${course}${
      item.completed ? " · 已完成" : item.overdue ? " · 逾期" : ""}`;
    return `<button type="button" class="week-event ${item.kind.toLowerCase()}${item.completed ? " done" : item.overdue ? " late" : ""}"
      data-action="open-item" data-id="${item.id}" aria-label="${key} ${h(label)}" title="${h(label)}"
      style="--start-hour:${minute / 60};--column:${index};--columns:${group.length}">
      <span class="week-event-time">${time}</span><span class="week-event-title">${h(item.title)}</span></button>`;
  }))).join("");
}

function weekCalendar(days, today, selected, byDay, courses) {
  const [start] = days;
  const end = days.at(-1);
  const format = key => `${Number(key.slice(5, 7))} 月 ${Number(key.slice(8, 10))} 日`;
  const year = start.slice(0, 4);
  const endYear = end.slice(0, 4);
  const headings = days.map((key, index) => `<div class="week-heading${key === selected ? " selected" : ""}"
    ${key === today ? 'aria-current="date"' : ""}><span>周${weekdays[index]}</span><strong>${format(key)}</strong></div>`).join("");
  const hours = Array.from({ length: 24 }, (_, hour) => `<span>${String(hour).padStart(2, "0")}:00</span>`).join("");
  const tracks = days.map(key => `<div class="week-track${key === today ? " today" : ""}">
    ${weekEvents(byDay.get(key) ?? [], courses)}</div>`).join("");
  return `<section class="panel week-panel" aria-labelledby="week-range">
    <div class="panel-head"><h2 id="week-range">${year} 年 ${format(start)} – ${endYear === year ? "" : `${endYear} 年 `}${format(end)}</h2>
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
    </div>
  </section>`;
}

async function schedulePage(epoch) {
  const [items, courses, ai] = await Promise.all([api("/api/schedule/items"), api("/api/courses"), api("/api/ai")]);
  if (epoch !== state.epoch) return;
  state.ai = ai;
  state.selectedDay ??= localInput(new Date()).slice(0, 10);
  view.innerHTML = pageHead("学业日程", `显示时区 ${state.profile.zoneId}`,
    '<button data-action="import">导入通知</button><button class="primary" data-action="add-item">新增事项</button>') +
    `<div id="agenda-content" class="schedule-layout">
      <aside class="panel schedule-sidebar" aria-label="月份与筛选">
        <div id="schedule-month"></div>
        <div class="schedule-filters">
          <label>类型<select id="kind-filter">${options([["", "全部类型"], ...Object.entries(kinds)], "")}</select></label>
          <label>课程<select id="course-filter">${options([["", "全部课程"], ["none", "未关联课程"],
            ...courses.map(course => [course.id, course.name])], "")}</select></label>
        </div>
      </aside>
      <div id="schedule-week" class="section-stack"></div>
    </div>`;
  const timed = items.filter(calendarTime).map(item => {
    const [key, time] = localInput(calendarTime(item)).split("T");
    const minute = Number(time.slice(0, 2)) * 60 + Number(time.slice(3));
    return { item, key, time, minute };
  });

  const update = (focusTarget) => {
    const today = localInput(new Date()).slice(0, 10);
    const kind = $("#kind-filter").value;
    const course = $("#course-filter").value;
    const matches = item => (!kind || kind === item.kind) &&
      (!course || course === (item.courseId == null ? "none" : String(item.courseId)));
    const selected = state.selectedDay;
    const date = new Date(`${selected}T00:00:00Z`);
    const weekStart = shiftDay(selected, -((date.getUTCDay() + 6) % 7));
    const days = Array.from({ length: 7 }, (_, index) => shiftDay(weekStart, index));
    const byDay = new Map();
    for (const entry of timed) {
      if (!matches(entry.item)) continue;
      if (!byDay.has(entry.key)) byDay.set(entry.key, []);
      byDay.get(entry.key).push(entry);
    }
    const month = date.getUTCMonth();
    $("#schedule-month").innerHTML = `<div class="panel-head"><h2>${date.getUTCFullYear()} 年 ${month + 1} 月</h2>
      <div class="controls calendar-controls">
        <button type="button" data-action="prev-month" aria-label="上个月">‹</button>
        <button type="button" data-action="next-month" aria-label="下个月">›</button>
      </div></div>${miniCalendar(date.getUTCFullYear(), month, today, selected, weekStart, days.at(-1), byDay)}`;
    const previous = $(".week-scroll");
    const sameWeek = previous?.dataset.week === weekStart;
    const previousTop = previous?.scrollTop;
    const previousLeft = previous?.scrollLeft;
    const unscheduled = items.filter(item => !calendarTime(item) && matches(item));
    const pendingOpen = $(".schedule-pending")?.open;
    $("#schedule-week").innerHTML = weekCalendar(days, today, selected, byDay, courses) + (unscheduled.length
      ? `<details class="panel schedule-pending"${pendingOpen ? " open" : ""}><summary>时间待补 · ${unscheduled.length} 项</summary>
        ${unscheduled.map(item => agendaRow(item, courses)).join("")}</details>` : "");
    const scroll = $(".week-scroll");
    if (sameWeek) {
      scroll.scrollTop = previousTop;
      scroll.scrollLeft = previousLeft;
    } else {
      const firstMinute = days.flatMap(key => byDay.get(key) ?? [])
        .reduce((earliest, entry) => Math.min(earliest, entry.minute), Infinity);
      const firstHour = Number.isFinite(firstMinute) ? Math.max(0, Math.floor(firstMinute / 60) - 1) : 8;
      scroll.scrollTop = firstHour * $(".week-hours span").offsetHeight;
    }
    if (focusTarget) {
      const selector = focusTarget === "select-day" ? `[data-day="${selected}"]` : `[data-action="${focusTarget}"]`;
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

  $("#kind-filter").onchange = $("#course-filter").onchange = () => update();
  const handleAction = async event => {
    const button = event.target.closest("[data-action]");
    if (!button) return;
    const action = button.dataset.action;
    const item = items.find(entry => entry.id === Number(button.dataset.id));
    try {
      switch (action) {
        case "today":
          state.selectedDay = localInput(new Date()).slice(0, 10);
          update(action);
          break;
        case "prev-week":
        case "next-week":
          state.selectedDay = shiftDay(state.selectedDay, action === "prev-week" ? -7 : 7);
          update(action);
          break;
        case "prev-month":
        case "next-month": {
          const direction = action === "prev-month" ? -1 : 1;
          const date = new Date(`${state.selectedDay}T00:00:00Z`);
          date.setUTCMonth(date.getUTCMonth() + direction, 1);
          state.selectedDay = dayKey(date);
          update(action);
          break;
        }
        case "select-day": state.selectedDay = button.dataset.day; update(action); break;
        case "add-item": itemEditor(courses, null, null); break;
        case "import": importNotice(courses); break;
        case "open-item":
          modal("日程详情", agendaRow(item, courses, false), () => () => itemEditor(courses, item, null), "编辑");
          $("#dialog-body .row").onclick = handleAction;
          break;
        case "edit-item": itemEditor(courses, item, null); break;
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
  update();
}

function itemEditor(courses, item, imported) {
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

function importNotice(courses) {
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
    return () => itemEditor(courses, null, { source, draft });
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
      ${entry.description ? `<p class="hint">${h(entry.description)}</p>` : ""}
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
      <a class="button" href="${base}/documents/${document.id}/download">下载</a>
      <button data-action="replace-file" data-id="${document.id}">替换</button>
      <button class="danger" data-action="delete-file" data-id="${document.id}">删除</button>
    </div>
  </div>`;
}

function answerMarkup(answer, base) {
  return `<p class="answer-body">${h(answer.answer)}</p>${answer.sufficient ? `
    <div class="citations">
      <h3>引用资料</h3>
      ${answer.citations.map(source => `<details>
        <summary>[${source.number}] ${h(source.documentName)}
          ${source.page ? " · 第 " + source.page + " 页" : ""}
          ${source.section ? " · " + h(source.section) : ""}</summary>
        <blockquote>${h(source.text)}</blockquote>
        <a href="${base}/documents/${source.documentId}/download">下载资料当前版本</a>
      </details>`).join("")}
    </div>` : ""}`;
}

async function courseReplyStream(response, progress) {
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
        const message = data.startsWith('"') ? JSON.parse(data) : data;
        if (type === "progress") progress(message);
        if (type === "problem") throw new Error(message);
      }
    }
  } finally {
    await reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}

function closeKnowledgeEditor() {
  state.closeKnowledgeEditor?.();
  state.closeKnowledgeEditor = null;
}

function trackKnowledgeWrite(writes, path, result) {
  // Returning to a course waits for its pending writes before reading that resource.
  const pending = Promise.allSettled([writes.get(path), result]);
  writes.set(path, pending);
  pending.then(() => {
    if (writes.get(path) === pending) writes.delete(path);
  });
  return result;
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
  view.innerHTML = pageHead("课程知识库", "",
    '<button class="primary" data-action="upload-file">上传资料</button>') +
    `<div class="page-filters">
      <label>课程<select id="knowledge-course">${options(courses.map(entry => [entry.id, entry.name]), course.id)}</select></label>
    </div>
    <div class="knowledge-layout">
      <aside class="knowledge-sidebar">
        ${panel("课程对话", '<div id="course-chat-threads" class="course-chat-threads"></div>', '<button type="button" id="new-course-chat">新对话</button>')}
        ${panel("课程资料", '<div id="document-status" class="panel-body" aria-live="polite" hidden></div><div id="document-list" aria-live="polite"></div>')}
      </aside>
      <section class="panel ask-panel course-chat-panel">
        <div class="panel-head"><h2>课程助手</h2><span class="hint" id="knowledge-course-name"></span></div>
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
  const selector = $("#knowledge-course");
  const documentStatus = $("#document-status");
  const documentList = $("#document-list");
  const form = $("#ask-form");
  const submit = $("#send-course-chat");
  const stop = $("#stop-course-chat");
  const startChat = $("#new-course-chat");
  const output = $("#course-chat-status");
  const messages = $("#course-chat-messages");
  const threadList = $("#course-chat-threads");
  const writes = state.knowledgeWrites;
  let selection = 0;

  function selectCourse(courseId) {
    clearTimeout(state.poll);
    closeKnowledgeEditor();
    state.knowledgeCourse = courseId;
    const selected = ++selection;
    const isCurrent = () => epoch === state.epoch && selected === selection;
    const base = `/api/courses/${courseId}/knowledge`;
    const documentsPath = base + "/documents";
    const chatPath = base + "/chat";
    const writeDocuments = result => trackKnowledgeWrite(writes, documentsPath, result);
    let documents = [];
    let documentRequest = 0;
    let conversation = null;
    let threads = [];
    $("#knowledge-course-name").textContent = courses.find(item => item.id === courseId)?.name ?? "";

    function loadError(container, failure, retry) {
      if (failure.status === 401) {
        state.csrf = null;
        showAuth();
      } else {
        container.innerHTML = `<p class="error" role="alert">${h(failure.message)}</p>
          <p><button type="button">重试</button></p>`;
        $("button", container).onclick = () => retry();
      }
    }

    async function refreshDocuments(showLoading = true) {
      if (!isCurrent()) return;
      clearTimeout(state.poll);
      const request = ++documentRequest;
      const isLatest = () => isCurrent() && request === documentRequest;
      if (showLoading) {
        documentStatus.hidden = false;
        documentStatus.innerHTML = '<p class="hint" role="status">正在加载课程资料…</p>';
      }
      try {
        const pending = writes.get(documentsPath);
        if (pending) await pending;
        if (!isLatest()) return;
        const latest = await api(documentsPath);
        if (!isLatest()) return;
        documents = latest;
        documentList.innerHTML = documents.map(document => documentRow(document, base)).join("") ||
          empty("还没有资料。支持文本型 PDF、TXT 和 Markdown。");
        documentStatus.hidden = true;
        if (documents.some(document => document.state === "INDEXING")) {
          state.poll = setTimeout(() => refreshDocuments(false), 1800);
        }
      } catch (failure) {
        if (isLatest()) {
          documentStatus.hidden = false;
          loadError(documentStatus, failure, refreshDocuments);
        }
      }
    }

    view.onclick = async event => {
      const button = event.target.closest("[data-action]");
      if (!button || !isCurrent()) return;
      const action = button.dataset.action;
      const id = Number(button.dataset.id);
      const document = documents.find(entry => entry.id === id);
      if (action === "upload-file" || (action === "replace-file" && document)) {
        state.closeKnowledgeEditor = fileEditor(base, document, embedding, writeDocuments, refreshDocuments, isCurrent);
        return;
      }
      if (!document) return;
      try {
        if (action === "delete-file" && confirm(`删除「${document.name}」及其索引？`)) {
          await writeDocuments(jsonWrite("DELETE", `${documentsPath}/${id}`));
          await refreshDocuments();
        } else if (action === "index-file") {
          if (!embedding.available) {
            notify("课程知识库的向量服务尚未配置。");
          } else if (confirm(`将「${document.name}」解析后的文本发送至 ${embedding.provider} 建立索引？`)) {
            button.disabled = true;
            await writeDocuments(jsonWrite("POST", `${documentsPath}/${id}/index`, { consent: true }));
            await refreshDocuments();
          }
        }
      } catch (failure) {
        if (!isCurrent()) return;
        button.disabled = false;
        notify(failure.message);
      }
    };

    let pending = null;
    let changingThread = false;
    const drawConversation = () => {
      let transcript = conversation.turns.map(turn => `
        <article class="course-chat-user"><strong>你</strong><p class="answer-body">${h(turn.question)}</p></article>
        <article class="course-chat-assistant"><strong>课程助手</strong>${answerMarkup(turn.reply, base)}</article>
      `).join("");
      if (pending) transcript += `
        <article class="course-chat-user"><strong>你</strong><p class="answer-body">${h(pending.question)}</p></article>
        <article class="course-chat-assistant"><strong>课程助手</strong><p id="course-chat-progress" class="hint" role="status">${h(pending.progress)}</p></article>`;
      messages.innerHTML = transcript || empty("可以问课件内容，也可以接着追问例子、区别或出处。");
      messages.scrollTop = messages.scrollHeight;
    };
    const drawThreads = () => {
      const busy = Boolean(pending) || changingThread;
      threadList.innerHTML = threads.map(thread =>
        `<button type="button" data-chat-thread="${h(thread.id)}" aria-current="${thread.id === conversation?.threadId ? "true" : "false"}" ${busy ? "disabled" : ""}>${h(thread.title)}</button>`
      ).join("") || empty("暂无对话记录。");
    };
    const updateComposer = () => {
      submit.disabled = !canAsk || !conversation || Boolean(pending) || changingThread;
      submit.hidden = Boolean(pending);
      stop.hidden = !pending;
      stop.disabled = !pending?.ready || pending.stopping;
      startChat.disabled = !conversation || Boolean(pending) || changingThread;
      drawThreads();
    };
    const selectChat = async thread => {
      if (!isCurrent() || !conversation || pending || changingThread) return;
      changingThread = true;
      updateComposer();
      try {
        const next = await trackKnowledgeWrite(writes, chatPath, thread
          ? jsonWrite("PUT", base + "/chat/threads/" + encodeURIComponent(thread))
          : jsonWrite("POST", base + "/chat/new"));
        if (!isCurrent()) return;
        conversation = next;
        form.elements.question.value = "";
        output.replaceChildren();
        drawConversation();
      } catch (failure) {
        if (isCurrent()) notify(failure.message);
      } finally {
        changingThread = false;
        if (isCurrent()) updateComposer();
      }
    };
    startChat.onclick = () => selectChat(null);
    threadList.onclick = event => {
      const thread = event.target.closest("[data-chat-thread]");
      if (thread && conversation && thread.dataset.chatThread !== conversation.threadId) selectChat(thread.dataset.chatThread);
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
        if (isCurrent()) updateComposer();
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
      if (!isCurrent() || !conversation || pending || changingThread || !canAsk) return;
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
      const operation = async () => {
        const response = await api(chatPath + "/live", {
          method: "POST", stream: true, signal: request.controller.signal,
          body: { question, requestId: request.id, consent: data.has("consent"), threadId: conversation.threadId,
            lastTurn: request.lastTurn }
        });
        request.ready = true;
        if (isCurrent()) updateComposer();
        return courseReplyStream(response, progress => {
          request.progress = progress;
          if (isCurrent()) $("#course-chat-progress").textContent = progress;
        });
      };
      try {
        const next = await trackKnowledgeWrite(writes, chatPath, operation());
        if (!isCurrent()) return;
        conversation = next;
        const history = await api(chatPath + "/threads").catch(() => threads);
        if (isCurrent()) threads = history;
      } catch (failure) {
        if (!isCurrent()) return;
        if (failure.name === "AbortError" || failure.status === 409) {
          conversation = await api(base + "/chat").catch(() => conversation);
          threads = await api(base + "/chat/threads").catch(() => threads);
        }
        if (!isCurrent()) return;
        const latest = conversation.turns.at(-1);
        if (failure.name === "AbortError" && latest?.question === question && latest.id > request.lastTurn) return;
        if (!form.elements.question.value) form.elements.question.value = question;
        output.innerHTML = failure.name === "AbortError"
          ? '<p class="hint">已停止生成。</p>'
          : `<p class="error" role="alert">${h(failure.message)}</p>`;
      } finally {
        pending = null;
        if (isCurrent()) {
          drawConversation();
          updateComposer();
        }
      }
    };
    async function loadConversation() {
      messages.innerHTML = '<p class="hint" role="status">正在加载课程对话…</p>';
      try {
        await writes.get(chatPath);
        if (!isCurrent()) return;
        const [next, history] = await Promise.all([api(chatPath), api(chatPath + "/threads")]);
        if (!isCurrent()) return;
        conversation = next;
        threads = history;
        drawConversation();
        updateComposer();
      } catch (failure) {
        if (isCurrent()) loadError(messages, failure, loadConversation);
      }
    }

    documentList.replaceChildren();
    documentStatus.hidden = false;
    form.reset();
    output.replaceChildren();
    updateComposer();
    refreshDocuments();
    loadConversation();
  }

  selector.onchange = () => selectCourse(Number(selector.value));
  selectCourse(course.id);
}

function fileEditor(base, document, embedding, writeDocuments, refresh, isCurrent) {
  const accountWrites = state.knowledgeWrites;
  return modal(document ? "替换课程资料" : "上传课程资料", `
    ${document ? `<p class="notice">替换「${h(document.name)}」会清理旧索引。</p>` : ""}
    <label>文档<input type="file" name="file" accept=".pdf,.txt,.md,.markdown" required></label>
    <p class="hint">支持文本型 PDF 和 UTF-8 TXT、Markdown。单个文件最大 90 MB。</p>
    ${embedding.available ? `<label class="check"><input type="checkbox" name="indexNow">
      上传后建立索引，同意将解析后的文档文本发送至 ${h(embedding.provider)}。</label>` : ""}`, async data => {
    if (data.get("file")?.size > 90_000_000) throw new Error("课程资料单个文件最大 90 MB。");
    const indexNow = data.has("indexNow");
    data.delete("indexNow");
    const path = base + "/documents" + (document ? "/" + document.id : "");
    const upload = jsonWrite(document ? "PUT" : "POST", path, data);
    const completion = writeDocuments(upload.then(async uploaded => {
      if (!indexNow || uploaded.state === "READY" || accountWrites !== state.knowledgeWrites) return;
      try {
        await jsonWrite("POST", `${base}/documents/${uploaded.id}/index`, { consent: true });
      } catch (failure) {
        return failure.message;
      }
    }));
    await upload;
    return async () => {
      const indexError = await completion;
      if (!isCurrent()) return;
      if (indexError) notify("文档已保存。" + indexError);
      await refresh();
    };
  }, document ? "确认替换" : "上传", isCurrent);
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
