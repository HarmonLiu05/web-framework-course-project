<script setup>
import { shallowRef } from "vue";
import { onPageLoad, adminView, api, displayTime, render } from "../workspace.js";

const report = shallowRef(null);
const amounts = shallowRef([]);
const integer = n => new Intl.NumberFormat("zh-CN").format(n);
const cost = (amount, currency) => new Intl.NumberFormat("zh-CN", {
  style: "currency", currency, maximumFractionDigits: 8
}).format(amount);
const sourceName = source => source === "USER_KEY" ? "个人 API Key" : "平台 API Key";
onPageLoad(async () => {
  const params = new URLSearchParams({ page: adminView.page });
  if (adminView.userId) params.set("userId", adminView.userId);
  const data = await api(`/api/admin?${params}`);
  const totals = new Map();
  for (const item of data.usage) {
    if (item.estimatedCost == null) continue;
    const key = `${item.currency}:${item.source}`;
    totals.set(key, (totals.get(key) || 0) + Number(item.estimatedCost));
  }
  amounts.value = [...totals].map(([key, amount]) => {
    const [currency, source] = key.split(":");
    return sourceName(source) + " " + cost(amount, currency);
  });
  report.value = data;
});
function selectUser(id) {
  adminView.userId = id;
  render();
}
</script>

<template>
  <p v-if="!report" class="hint" role="status">加载中…</p>
  <template v-else>
    <header class="page-head">
      <div><h1>管理员</h1><p class="hint">查看账号、微信连接和 AI API 用量。</p></div>
      <div class="controls"><button id="admin-refresh" type="button" @click="render">刷新</button></div>
    </header>
    <section class="panel">
      <div class="panel-head"><h2>用户状态（{{ integer(report.totalUsers) }}）</h2></div>
      <p v-if="!report.users.length" class="empty">暂无用户。</p>
      <div v-for="user in report.users" :key="user.id" class="row">
        <div class="row-body">
          <div class="row-title">{{ user.username }} <span class="tag">{{ user.online ? "微信运行中" : user.bound ? "已绑定 · 暂停" : "微信未绑定" }}</span></div>
          <p class="hint">最近登录 {{ user.lastLogin ? displayTime(user.lastLogin) : "暂无记录" }} · {{ user.customModel ? "个人 API Key" : "平台 API Key" }}</p>
          <p class="hint">模型请求 {{ integer(user.calls) }} 次 · 失败 {{ integer(user.failedCalls) }} 次</p>
        </div>
        <button :data-admin-user="user.id" type="button" @click="selectUser(user.id)">查看用量</button>
      </div>
      <div class="controls">
        <button id="admin-prev" type="button" :disabled="report.page === 0" @click="adminView.page--; render()">上一页</button>
        <button id="admin-next" type="button" :disabled="(report.page + 1) * 50 >= report.totalUsers" @click="adminView.page++; render()">下一页</button>
      </div>
    </section>
    <section class="panel">
      <div class="panel-head"><h2>API 费用估算</h2>
        <button v-if="adminView.userId" id="admin-all" type="button" @click="selectUser('')">查看全站</button>
      </div>
      <p class="hint">{{ adminView.userId ? "账号 ID " + adminView.userId : "全站" }} · 从开通统计起累计。金额按模型单价估算，实际扣费以服务商账单为准。</p>
      <p v-for="total in amounts" :key="total" class="hint">{{ total }}</p>
      <p v-if="!report.usage.length" class="empty">暂无 API 调用记录。</p>
      <div v-for="(item, index) in report.usage" :key="index" class="row">
        <div class="row-body">
          <div class="row-title">{{ item.model }}</div>
          <p class="hint">{{ item.provider }} · {{ sourceName(item.source) }} · {{ integer(item.calls) }} 次请求</p>
          <p class="hint">输入 {{ integer(item.inputTokens) }} · 输出 {{ integer(item.outputTokens) }} token{{ item.unpricedCalls ? " · " + integer(item.unpricedCalls) + " 次未计价" : "" }}</p>
        </div>
        <span class="tag">{{ item.estimatedCost === null ? "未计价" : cost(item.estimatedCost, item.currency) }}</span>
      </div>
    </section>
  </template>
</template>
