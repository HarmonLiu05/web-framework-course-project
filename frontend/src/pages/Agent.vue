<script setup>
import { ref, computed } from "vue";
import { onPageLoad, state, api, jsonWrite, notify, modal, render } from "../workspace.js";

const epoch = state.epoch;
const status = ref(null);
const scan = computed(() => status.value?.scan);
const scanning = computed(() => ["STARTING", "WAITING", "SCANNED", "VERIFY"].includes(scan.value?.phase));
const scanPath = computed(() => `/api/agent/weixin/connect/${encodeURIComponent(scan.value.id)}`);
const model = computed(() => status.value?.model);
const providers = { PICPI: "PicPi", DEEPSEEK: "DeepSeek", OPENAI: "OpenAI", DASHSCOPE: "阿里云百炼" };
const source = ref("platform");
const consent = ref(false);
const saving = ref(false);
const connecting = ref(false);

onPageLoad(async () => {
  status.value = await api("/api/agent/weixin");
  if (epoch !== state.epoch) return;
  source.value = model.value?.enabled ? "custom" : "platform";
  consent.value = status.value.modelConsent;
  if (scanning.value) state.poll = setTimeout(poll, 1200);
});

async function poll() {
  if (epoch !== state.epoch) return;
  try {
    const latest = await api(scanPath.value);
    if (epoch !== state.epoch) return;
    if (latest.phase !== scan.value.phase || latest.message !== scan.value.message) render();
    else state.poll = setTimeout(poll, 1200);
  } catch (failure) {
    if (epoch !== state.epoch) return;
    if (failure.status === 404) render();
    else notify(failure.message);
  }
}

async function update(method, path, body, message) {
  try {
    await jsonWrite(method, path, body);
    if (epoch !== state.epoch) return;
    if (message) notify(message);
    render();
  } catch (failure) {
    notify(failure.message);
  }
}

function saveModel(event) {
  const values = new FormData(event.currentTarget);
  values.delete("source");
  const settings = Object.fromEntries(Array.from(values, ([key, value]) => [key, value.trim()]));
  const platform = source.value === "platform";
  return update("PUT", "/api/agent/weixin/model" + (platform ? "/platform" : ""),
    platform ? undefined : settings, "模型配置已保存。");
}

async function saveConsent() {
  if (!status.value.bound) return;
  saving.value = true;
  try {
    await jsonWrite("PUT", "/api/agent/weixin/consent", { enabled: consent.value });
    status.value.modelConsent = consent.value;
  } catch (failure) {
    consent.value = status.value.modelConsent;
    notify(failure.message);
  } finally {
    saving.value = false;
  }
}

async function connect() {
  connecting.value = true;
  await update("POST", "/api/agent/weixin/connect", { enabled: consent.value });
  connecting.value = false;
}

function unlink() {
  modal("解除微信绑定", "<p>解除后将停止此微信的消息收发。文件和会话仍保存在本机，下次可重新扫码。</p>", async () => {
    await jsonWrite("DELETE", "/api/agent/weixin/binding");
    return render;
  }, "解除绑定");
}
</script>

<template>
  <p v-if="!status" class="hint" role="status">加载中…</p>
  <template v-else>
    <header class="page-head">
      <div><h1>微信 Agent</h1><p class="hint">扫码绑定微信机器人并管理连接。</p></div>
      <div class="controls"><button type="button" id="agent-refresh" @click="render">刷新</button></div>
    </header>
    <section class="panel">
      <div class="panel-head"><h2>微信连接</h2></div>
      <div class="panel-body form-stack">
        <div class="controls">
          <span class="tag">{{ status.bound ? "已绑定" : "待绑定" }}</span>
          <span class="tag">{{ status.gatewayRunning ? "网关运行中" : "网关未运行" }}</span>
          <span class="tag">{{ status.modelAvailable ? "AI 已配置" : "AI 未配置" }}</span>
        </div>
        <p v-if="status.bound" class="hint">微信指令：本周DDL、文件、读文件 文件名、记住 内容、新对话。</p>
        <label class="check"><input type="checkbox" id="agent-consent" v-model="consent" :disabled="saving" @change="saveConsent">
          允许主模型读取当前问题、近期对话、当前微信会话的最近截图、工作区笔记和相关日程。查询文件或课件时，也会发送相关节选。</label>
        <button v-if="scanning" type="button" id="agent-scan-cancel" @click="update('DELETE', scanPath)">取消扫码</button>
        <div v-else class="controls">
          <button type="button" id="agent-scan" class="primary" :disabled="connecting" @click="connect">{{ status.bound ? "重新扫码" : "扫码绑定" }}</button>
          <button v-if="status.bound" type="button" id="agent-unlink" @click="unlink">解除微信绑定</button>
        </div>
        <div v-if="scan" class="form-stack">
          <p class="hint" role="status">{{ scan.message }}</p>
          <img v-if="['WAITING', 'SCANNED'].includes(scan.phase)" class="weixin-qr" :src="scanPath + '/qr'" width="240" height="240" alt="微信登录绑定二维码">
          <form v-if="scan.phase === 'VERIFY'" class="form-stack" id="agent-scan-pin" @submit.prevent="update('POST', scanPath + '/pin', {code: $event.target.elements.code.value})">
            <label>手机上显示的验证码<input name="code" type="password" inputmode="numeric" pattern="[0-9]{1,12}" maxlength="12" required></label>
            <button type="submit" class="primary">确认验证码</button>
          </form>
        </div>
      </div>
    </section>
    <section class="panel">
      <div class="panel-head"><h2>AI 模型配置</h2></div>
      <form class="panel-body form-stack" id="agent-model-form" autocomplete="off" @submit.prevent="saveModel">
        <label>模型来源<select name="source" v-model="source">
          <option value="platform">平台自带</option>
          <option value="custom">用户自定义</option>
        </select></label>
        <fieldset class="agent-model-fields form-stack" id="agent-model-fields" :hidden="source === 'platform'" :disabled="source === 'platform'">
          <label>服务商<select name="provider" :value="model?.provider || 'PICPI'">
            <option v-for="(name, id) in providers" :key="id" :value="id">{{ name }}</option>
          </select></label>
          <label>主模型<input name="model" :value="model?.model || ''" maxlength="160" required></label>
          <label>API Key<input name="apiKey" type="password" autocomplete="new-password" maxlength="1024"
            :placeholder="model ? '留空保留当前服务商的密钥' : '首次配置请输入 API Key'"></label>
        </fieldset>
        <div class="controls"><button type="submit" class="primary">保存模型配置</button></div>
      </form>
    </section>
  </template>
</template>
