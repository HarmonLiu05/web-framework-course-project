<script setup>
import { shallowRef } from "vue";
import { onPageLoad, kinds, api, courseName, displayTime, calendarTime } from "../workspace.js";

const groups = shallowRef([]);
const date = shallowRef("");
onPageLoad(async () => {
  const [overview, courses] = await Promise.all([api("/api/overview"), api("/api/courses")]);
  date.value = new Intl.DateTimeFormat("zh-CN", { dateStyle: "full", timeZone: "UTC" })
    .format(new Date(overview.today + "T00:00:00Z"));
  groups.value = [
    { title: "待办与近期截止", items: overview.deadlines, empty: "近期没有待办事项。" },
    { title: "未来两周考试", items: overview.exams, empty: "未来两周没有考试。" }
  ].map(group => ({ ...group, courses }));
});
</script>

<template>
  <p v-if="!date" class="hint" role="status">加载中…</p>
  <template v-else>
    <header class="page-head">
      <div><h1>学业概览</h1><p class="hint">{{ date }}</p></div>
      <div class="controls"><a class="button primary" href="#schedule">打开日历</a></div>
    </header>
    <div class="columns">
      <section v-for="group in groups" :key="group.title" class="panel">
        <div class="panel-head"><h2>{{ group.title }}</h2></div>
        <p v-if="!group.items.length" class="empty">{{ group.empty }}</p>
        <div v-for="item in group.items" :key="item.id" class="row">
          <div class="row-body">
            <div class="row-title">{{ item.title }}
              <span class="tag" :class="{ exam: item.kind === 'EXAM' }">{{ kinds[item.kind] }}</span>
              <span v-if="item.overdue" class="tag late">逾期</span>
            </div>
            <p class="hint">{{ displayTime(calendarTime(item)) }} · {{ courseName(group.courses, item.courseId) }}{{ item.location ? " · " + item.location : "" }}</p>
          </div>
        </div>
      </section>
    </div>
  </template>
</template>
