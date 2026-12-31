<script setup>
import { shallowRef, nextTick } from "vue";
import { onPageLoad, $, state, kinds, weekdays, h, renderMarkdown, api, jsonWrite, notify, modal, empty, tag, courseName, options, zonedParts, localInput, displayTime, calendarTime, render } from "../workspace.js";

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

const courseList = shallowRef([]);
let handleAction;
let filter;
const ready = shallowRef(false);
const epoch = state.epoch;
onPageLoad(async () => {
  const [items, courses, ai, weekly] = await Promise.all([
    api("/api/schedule/items"), api("/api/courses"), api("/api/ai"), api("/api/schedule/weekly")
  ]);
  if (epoch !== state.epoch) return;
  state.ai = ai;
  state.selectedDay ??= localInput(new Date()).slice(0, 10);
  courseList.value = courses;
  ready.value = true;
  await nextTick();
  if (epoch !== state.epoch) return;
  const dialog = $("#dialog");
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

  filter = () => update().catch(failure => notify(failure.message));
  handleAction = async event => {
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
  await update();
});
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

</script>

<template>
  <p v-if="!ready" class="hint" role="status">加载中…</p>
  <template v-else>
    <header class="page-head" @click="handleAction($event)">
      <div><h1>学业日程</h1><p class="hint">按周查看课程、截止事项与考试 · 时区 {{ state.profile.zoneId }}</p></div>
      <div class="controls"><button data-action="manage-weekly">重复日程</button><button data-action="import">导入通知</button><button class="primary" data-action="add-item">新增事项</button></div>
    </header>
    <div id="agenda-content" class="schedule-layout" @click="handleAction($event)">
      <aside class="panel schedule-sidebar" aria-label="月份与筛选">
        <div id="schedule-month"></div>
        <div class="schedule-filters">
          <label>类型<select id="kind-filter" @change="filter()">
            <option value="">全部类型</option>
            <option v-for="(name, key) in kinds" :key="key" :value="key">{{ name }}</option>
            <option value="WEEKLY">每周重复</option>
          </select></label>
          <label>课程<select id="course-filter" @change="filter()">
            <option value="">全部课程</option><option value="none">未关联课程</option>
            <option v-for="course in courseList" :key="course.id" :value="course.id">{{ course.name }}</option>
          </select></label>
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
    </div>
  </template>
</template>
