<script setup>
import { shallowRef } from "vue";
import { onPageLoad, state, chapterStates, h, renderMarkdown, api, jsonWrite, notify, modal, options, render } from "../workspace.js";

const data = shallowRef(null);
const epoch = state.epoch;
onPageLoad(async () => {
  const courses = await api("/api/courses");
  if (epoch !== state.epoch) return;
  const course = courses.find(entry => entry.id === state.chapterCourse) ?? courses[0];
  state.chapterCourse = course?.id ?? null;
  const base = course ? `/api/courses/${course.id}/chapters` : "";
  const chapters = course ? await api(base) : [];
  if (epoch !== state.epoch) return;
  data.value = { courses, course, base, chapters };
});

async function changeStatus(select, chapter) {
  const { base } = data.value;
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
}

async function action(type, id) {
  const { courses, course, chapters, base } = data.value;
  const selectedCourse = courses.find(entry => entry.id === id);
  const chapter = chapters.find(entry => entry.id === id);
  try {
    switch (type) {
      case "choose-course": state.chapterCourse = id; await render(); break;
      case "delete-course":
        if (confirm(`删除「${selectedCourse.name}」？该课程的章节和资料会一并删除，日程事项会保留并解除课程关联。`)) {
          await jsonWrite("DELETE", "/api/courses/" + id);
          await render();
        }
        break;
      case "go-knowledge": state.knowledgeCourse = course.id; location.hash = "knowledge"; break;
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

</script>

<template>
  <p v-if="!data" class="hint" role="status">加载中…</p>
  <template v-else>
    <header class="page-head">
      <div><h1>课程与章节</h1></div>
      <div class="controls"><button class="primary" data-action="create-course" @click="courseEditor(null)">新增课程</button></div>
    </header>
    <div class="columns">
      <section class="panel">
        <div class="panel-head"><h2>课程列表</h2></div>
        <p v-if="!data.courses.length" class="empty">还没有课程。请先新增一门课程。</p>
        <div class="row" v-for="entry in data.courses" :key="entry.id">
          <div class="row-body">
            <button class="course-link" data-action="choose-course" :data-id="entry.id" :aria-current="entry.id === data.course.id" @click="action('choose-course', entry.id)">{{ entry.name }}</button>
            <div v-if="entry.description" v-html="renderMarkdown(entry.description)"></div>
          </div>
          <div class="row-actions">
            <button data-action="edit-course" :data-id="entry.id" @click="courseEditor(entry)">编辑</button>
            <button class="danger" data-action="delete-course" :data-id="entry.id" @click="action('delete-course', entry.id)">删除</button>
          </div>
        </div>
      </section>
      <section v-if="data.course" class="panel">
        <div class="panel-head">
          <h2>{{ data.course.name }}</h2>
          <div class="controls">
            <button data-action="go-knowledge" @click="action('go-knowledge')">查看资料</button>
            <button data-action="create-chapter" @click="action('create-chapter')">新增章节</button>
          </div>
        </div>
        <p v-if="!data.chapters.length" class="empty">该课程还没有章节。</p>
        <div class="row" v-for="chapter in data.chapters" :key="chapter.id">
          <div class="row-body"><span class="hint">第 {{ chapter.position }} 项</span>
            <div class="row-title">{{ chapter.name }}</div>
          </div>
          <div class="row-actions">
            <select class="inline-select" :data-chapter="chapter.id" :aria-label="chapter.name + '的学习状态'" :value="chapter.status" @change="changeStatus($event.target, chapter)">
              <option v-for="(label, key) in chapterStates" :key="key" :value="key">{{ label }}</option>
            </select>
            <button data-action="edit-chapter" :data-id="chapter.id" @click="action('edit-chapter', chapter.id)">编辑</button>
            <button class="danger" data-action="delete-chapter" :data-id="chapter.id" @click="action('delete-chapter', chapter.id)">删除</button>
          </div>
        </div>
      </section>
    </div>
  </template>
</template>
