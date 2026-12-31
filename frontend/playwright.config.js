import { defineConfig } from "@playwright/test";

const api = "http://127.0.0.1:18081";
const baseURL = "http://127.0.0.1:4174";

export default defineConfig({
  testDir: "./tests",
  timeout: 60000,
  use: {
    baseURL,
    launchOptions: { executablePath: process.env.CHROMIUM_PATH }
  },
  webServer: [
    {
      cwd: "../target",
      command: "java -jar academic-workspace-0.1.0-SNAPSHOT.jar --server.address=127.0.0.1 --server.port=18081 --spring.datasource.url=jdbc:h2:mem:browser --academic.weixin.agent-enabled=false --academic.weixin.state-dir=browser-test/weixin",
      url: api + "/api/session/csrf",
      timeout: 120000
    },
    {
      command: "node node_modules/vite/bin/vite.js preview --port 4174 --strictPort --bypass-lock",
      gracefulShutdown: { signal: "SIGTERM", timeout: 5000 },
      env: { API_TARGET: api },
      url: baseURL
    }
  ]
});
