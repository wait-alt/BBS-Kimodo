import fs from "node:fs";
import path from "node:path";
import assert from "node:assert/strict";
import { chromium } from "playwright";

const url = process.env.STUDIO_TEST_URL || "http://127.0.0.1:18091";
const output = path.resolve(
  process.env.STUDIO_TEST_OUTPUT || "../runtime/studio-validation/browser",
);
const skipGeneration = process.argv.includes("--skip-generation");
if (skipGeneration && process.argv.includes("--generate")) {
  throw new Error("--generate and --skip-generation cannot be used together");
}
fs.mkdirSync(output, { recursive: true });
const browser = await chromium.launch({
  executablePath:
    "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
  headless: true,
  args: ["--disable-background-networking", "--enable-unsafe-swiftshader"],
});
const errors = [],
  consoleErrors = [];
try {
  const page = await browser.newPage({
    viewport: { width: 1600, height: 1000 },
  });
  page.on("pageerror", (error) => errors.push(String(error)));
  page.on("console", (message) => {
    if (message.type() === "error") consoleErrors.push(message.text());
  });
  await page.goto(url);
  await page.getByRole("button", { name: "生成动作", exact: true }).waitFor();
  const loadedModule = async (name) =>
    page.evaluate((fragment) =>
      performance
        .getEntriesByType("resource")
        .some((entry) => entry.name.includes(fragment)),
    name);
  await page.waitForTimeout(300);
  assert.equal(await loadedModule("LegacyWorkspace"), false);
  assert.equal(await loadedModule("RigEditor"), false);
  await page.getByRole("button", { name: "完整旧版 Kimodo" }).click();
  await page.getByText("完整保留旧版编辑器", { exact: true }).waitFor();
  assert.equal(await loadedModule("LegacyWorkspace"), true);
  await page.getByRole("button", { name: "Studio 编辑工作区" }).click();
  await page
    .waitForResponse((response) => response.url().endsWith("/api/skin"), {
      timeout: 30000,
    })
    .catch(() => {});
  await page.waitForTimeout(2000);
  await page.screenshot({ path: path.join(output, "01-workspace.png") });
  const fixture = path.resolve(
    process.env.STUDIO_TEST_FIXTURE ||
      "../runtime/editor-exports/c9acfc843ed34b9dba2d9c1f46ad308c/motion.npz",
  );
  await page.locator("input[type=file]").first().setInputFiles(fixture);
  await page
    .getByText("动作已导入本地资源库", { exact: true })
    .waitFor({ timeout: 30000 });
  await page.getByRole("button", { name: "播放", exact: true }).click();
  const frameRequests = [];
  const watch = (request) => {
    if (/\/api\/motions\/[a-f0-9]{32}$/.test(request.url()))
      frameRequests.push(request.url());
  };
  page.on("request", watch);
  await page.waitForTimeout(800);
  page.off("request", watch);
  assert.equal(
    frameRequests.length,
    0,
    "Playback must not request frames from the backend",
  );
  assert.notEqual(
    (await page.locator(".timecode").innerText()).slice(0, 4),
    "0.00",
  );
  await page.getByRole("button", { name: "暂停", exact: true }).click();
  await page
    .getByLabel("动作描述", { exact: true })
    .fill("A person walks forward.");
  await page.getByLabel("工程名称").fill("Studio browser regression");
  await page.getByRole("button", { name: "保存工程", exact: true }).click();
  await page.getByText(/工程已保存/).waitFor();
  await page
    .getByRole("button", { name: "添加提示词条带", exact: true })
    .click();
  const strips = page.locator(".prompt-strip");
  await strips.nth(0).click();
  await strips.nth(1).click({ modifiers: ["Control"] });
  await strips.nth(0).click({ button: "right" });
  assert.equal(await page.locator(".native-prompt-strip.selected").count(), 2);
  await page.getByRole("button", { name: "编辑提示词", exact: true }).click();
  await page
    .getByLabel("条带提示词", { exact: true })
    .fill("Both selected strips");
  await page.getByRole("button", { name: "完成", exact: true }).click();
  assert.equal(
    await page
      .locator(".prompt-strip")
      .filter({ hasText: "Both selected strips" })
      .count(),
    2,
  );
  await page.getByRole("button", { name: "撤销 Ctrl+Z", exact: true }).click();
  assert.equal(
    await page
      .locator(".prompt-strip")
      .filter({ hasText: "Both selected strips" })
      .count(),
    0,
  );
  await page.getByRole("button", { name: "打开工程", exact: true }).click();
  await page
    .getByRole("button", { name: /Studio browser regression/ })
    .first()
    .click();
  await page.locator(".modal-backdrop").waitFor({ state: "hidden" });
  assert.equal(await page.locator(".prompt-strip").count(), 1);
  assert.equal(
    await page.getByLabel("动作描述", { exact: true }).inputValue(),
    "A person walks forward.",
  );
  await page.reload();
  await page.getByRole("button", { name: "生成动作", exact: true }).waitFor();
  assert.equal(
    await page.getByLabel("动作描述", { exact: true }).inputValue(),
    "A person walks forward.",
  );
  await page.waitForTimeout(1500);
  await page.screenshot({
    path: path.join(output, "02-motion-and-project.png"),
  });
  const widthBefore = await page
    .locator(".left-panel")
    .evaluate((element) => element.getBoundingClientRect().width);
  const divider = await page.locator(".resize-handle.x").first().boundingBox();
  await page.mouse.move(divider.x + 2, divider.y + 100);
  await page.mouse.down();
  await page.mouse.move(divider.x + 72, divider.y + 100, { steps: 8 });
  await page.mouse.up();
  assert(
    (await page
      .locator(".left-panel")
      .evaluate((element) => element.getBoundingClientRect().width)) >
      widthBefore + 50,
  );
  const model = {
    texture: [16, 16],
    groups: {
      body: {
        origin: [0, 0, 0],
        cubes: [
          {
            from: [-4, 0, -4],
            size: [8, 24, 8],
            origin: [0, 0, 0],
            uvs: [0, 0],
          },
        ],
      },
    },
  };
  await page
    .locator("input[type=file]")
    .nth(1)
    .setInputFiles({
      name: "model.bbs.json",
      mimeType: "application/json",
      buffer: Buffer.from(JSON.stringify(model)),
    });
  await page.getByText(/模型已导入。/).waitFor();
  await page.getByRole("button", { name: "骨架适配", exact: true }).click();
  await page.getByRole("heading", { name: "骨架适配" }).waitFor();
  assert.equal(await loadedModule("RigEditor"), true);
  await page.getByRole("button", { name: "关闭骨架适配" }).click();
  await page.waitForTimeout(800);
  await page.screenshot({ path: path.join(output, "03-model-reference.png") });
  await page.locator(".scene-item").first().click();
  if (!process.argv.includes("--generate") && !skipGeneration) {
    const generated = page
      .locator(".motion-card")
      .filter({ hasText: "A person waves their right hand." });
    if ((await generated.count()) >= 2) {
      await generated.first().click();
      await page
        .getByRole("button", { name: "并排比较", exact: true })
        .waitFor();
      await page.getByRole("button", { name: "并排比较", exact: true }).click();
      assert.match(await page.locator(".timecode").innerText(), /1\.00 s/);
      await page.getByRole("button", { name: "退出比较", exact: true }).click();
    }
    const before = await page
      .locator(".motion-card.selected strong")
      .innerText();
    await page
      .getByLabel("动作描述", { exact: true })
      .fill("A person stands still.");
    await page.getByRole("button", { name: "生成动作", exact: true }).click();
    await page.getByRole("button", { name: "取消生成", exact: true }).click();
    await page.getByText(/任务已取消/).waitFor({ timeout: 30000 });
    assert.equal(
      await page.locator(".motion-card.selected strong").innerText(),
      before,
    );
  }
  if (process.argv.includes("--generate")) {
    await page.getByLabel("时长 / 秒", { exact: true }).fill("1");
    await page.getByLabel("生成步数", { exact: true }).fill("10");
    await page.getByLabel("候选数量", { exact: true }).fill("2");
    await page
      .getByLabel("动作描述", { exact: true })
      .fill("A person waves their right hand.");
    await page.getByRole("button", { name: "生成动作", exact: true }).click();
    const events = [];
    page.on("response", async (response) => {
      if (/\/api\/jobs\/[a-f0-9]{32}$/.test(response.url())) {
        try {
          const value = await response.json();
          events.push({
            phase: value.phase,
            progress: value.progress,
            detail: value.progress_detail,
          });
        } catch {}
      }
    });
    await page.getByText(/已采用第一个候选/).waitFor({ timeout: 360000 });
    await page.getByRole("button", { name: "并排比较", exact: true }).click();
    await page.waitForTimeout(1500);
    await page.screenshot({
      path: path.join(output, "04-real-candidates.png"),
    });
    await page.getByRole("button", { name: "退出比较", exact: true }).click();
    await page.getByRole("button", { name: "候选 2", exact: true }).click();
    await page.waitForTimeout(500);
    await page.getByRole("button", { name: "候选 1", exact: true }).click();
    await page.getByRole("button", { name: "发送到 BBS", exact: true }).click();
    await page.getByText(/动作已发送到 BBS/).waitFor();
    fs.writeFileSync(
      path.join(output, "real-progress.json"),
      JSON.stringify(events, null, 2),
    );
    assert(
      events.some((e) => e.phase === "sampling" && e.detail?.total > 0),
      "No measured denoising progress",
    );
  }
  assert.deepEqual(errors, []);
  assert.deepEqual(consoleErrors, []);
  fs.writeFileSync(
    path.join(output, "report.json"),
    JSON.stringify(
      {
        passed: true,
        realBrowser: true,
        realGeneration: process.argv.includes("--generate"),
        errors,
        consoleErrors,
      },
      null,
      2,
    ),
  );
  console.log("STUDIO_BROWSER_OK", output);
} catch (error) {
  console.error(error, errors, consoleErrors);
  process.exitCode = 1;
} finally {
  await browser.close();
}
