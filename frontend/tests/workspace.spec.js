import { test, expect } from "@playwright/test";
import { randomUUID } from "node:crypto";

test("独立前端通过代理完成登录、日程、课程、资料预览和退出", async ({ page }) => {
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  const username = "ui_" + randomUUID().slice(0, 8);
  const password = randomUUID();
  const action = name => page.locator('[data-action="' + name + '"]').first();
  const save = async () => {
    await page.locator("#dialog-submit").click();
    await expect(page.locator("#dialog")).toBeHidden();
  };

  await page.goto("/");
  await page.locator("[data-mode=register]").click();
  await page.locator("[name=username]").fill(username);
  await page.locator("[name=password]").fill(password);
  await page.locator("#auth-submit").click();
  await expect(page.locator("#profile-name")).toHaveText(username);
  await page.getByText("打开日历").click();
  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: 900 });
    await expect(page.locator(".day-agenda-list")).toBeVisible();
    await expect(page.locator(".week-grid")).toHaveCount(0);
    await expect(page.locator(".day-chip")).toHaveCount(7);
    await action("next-week").click();
    await action("today").click();
    await expect(page.locator('.day-chip[aria-pressed="true"]')).toHaveAttribute("aria-current", "date");
  }
  await page.setViewportSize({ width: 1440, height: 900 });
  await action("add-item").click();
  await page.locator("[name=title]").fill("数据库实验");
  await save();
  await expect(page.locator("#toast")).toHaveText("事项已保存。");
  await page.reload();
  await expect(page.locator("#schedule-week")).toContainText("数据库实验");

  await page.locator('#nav a[href="#knowledge"]').click();
  await page.getByRole("link", { name: "创建课程" }).click();
  await action("create-course").click();
  await page.locator("#dialog [name=name]").fill("数据库");
  await page.locator("[name=description]").fill("**SQL** $x^2$");
  await save();
  await expect(page.locator(".markdown-content math")).toBeVisible();
  await action("create-chapter").click();
  await page.locator("#dialog [name=name]").fill("第一章");
  await save();
  await page.locator("[data-chapter]").selectOption("COMPLETED");
  await expect(page.locator("#toast")).toHaveText("章节状态已保存。");
  await action("go-knowledge").click();
  await page.getByRole("button", { name: "梳理重点" }).click();
  await expect(page.locator("#ask-form textarea")).toHaveValue(/复习提纲/);
  await page.setViewportSize({ width: 390, height: 844 });
  await action("upload-file").click();
  await page.locator("[name=file]").setInputFiles({
    name: "notes.md", mimeType: "text/markdown", buffer: Buffer.from("**SQL**")
  });
  await save();
  const search = page.locator(".kb-search input");
  await search.fill("不存在的资料");
  await expect(page.locator("#document-list")).toContainText("没有匹配的资料");
  await search.fill("NOTES");
  await page.getByRole("button", { name: /notes\.md/ }).click();
  await action("preview-markdown").click();
  await expect(page.locator("#dialog strong")).toHaveText("SQL");
  await page.locator("#dialog-close").click();
  await page.locator(".kb-switch").getByText("历史对话").click();
  await expect(page.locator("#course-chat-threads")).toContainText("还没有对话记录");
  await page.locator(".kb-switch").getByText("课程问答").click();
  await expect(page.locator("#ask-form textarea")).toHaveValue(/复习提纲/);
  await page.locator('#nav a[href="#agent"]').click();
  await page.locator("[name=source]").selectOption("custom");
  await expect(page.locator("#agent-model-fields")).toBeEnabled();
  await page.locator("#logout-button").click();
  await expect(page.locator("#auth-form")).toBeVisible();
  expect(errors).toEqual([]);
});
