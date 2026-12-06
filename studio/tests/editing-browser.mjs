// Browser integration against isolated Studio test storage; no user project edits.
import fs from "node:fs";
import path from "node:path";
import assert from "node:assert/strict";
import { chromium } from "playwright";
const url = process.env.STUDIO_TEST_URL || "http://127.0.0.1:18091";
const output = path.resolve("../runtime/studio-validation/editing");
fs.mkdirSync(output, { recursive: true });
const browser = await chromium.launch({
  executablePath:
    "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
  headless: true,
  args: ["--enable-unsafe-swiftshader"],
});
const errors = [];
try {
  const page = await browser.newPage({
    viewport: { width: 1700, height: 1050 },
  });
  page.on("pageerror", (e) => errors.push(String(e)));
  page.on("console", (m) => {
    if (m.type() === "error") errors.push(m.text());
  });
  await page.goto(url);
  const fixture = path.resolve(
    "../runtime/studio-validation/data/jobs/e8e3d844c52a40919e9a683fb582e66c/motion.npz",
  );
  await page.locator("input[type=file]").first().setInputFiles(fixture);
  await page.getByText("动作已导入本地资源库", { exact: true }).waitFor();
  await page
    .getByRole("button", { name: "＋ 全身关键帧", exact: true })
    .click();
  await page.getByLabel("编辑骨骼 · 点击视口节点选择").check();
  await page
    .getByLabel("当前骨骼", { exact: true })
    .selectOption({ label: "RightArm" });
  await page.getByLabel("局部旋转 / 度 Z", { exact: true }).fill("35");
  await page.getByRole("button", { name: "保存工程", exact: true }).click();
  await page.getByText(/工程已保存/).waitFor();
  const draft = () =>
    page.evaluate(() =>
      JSON.parse(localStorage.getItem("kimodo-studio-draft-v1")),
    );
  await page.waitForTimeout(400);
  const original = await draft();
  assert.equal(original.actors[0].edit.poses.length, 1);
  assert.equal(original.actors[0].edit.poses[0].rotations.length, 77);
  assert(
    original.actors[0].edit.poses[0].rotations.some(
      (q) => Math.abs(q[0]) + Math.abs(q[1]) + Math.abs(q[2]) > 0.05,
    ),
  );
  const key = page.locator(".key-marker.poses");
  const box = await key.boundingBox();
  const lane = await page.locator('[data-track="poses"]').boundingBox();
  await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
  await page.mouse.down();
  await page.mouse.move(lane.x + lane.width * 0.45, box.y + box.height / 2, {
    steps: 6,
  });
  await page.mouse.up();
  await page.waitForTimeout(400);
  assert((await draft()).actors[0].edit.poses[0].time > 0.3);
  await page
    .getByRole("button", { name: "＋ 水平根节点", exact: true })
    .click();
  await page.getByLabel("水平根位置 / 米 X", { exact: true }).fill("0.15");
  await page.getByLabel("选区开始", { exact: true }).fill("0.2");
  await page.getByLabel("选区结束", { exact: true }).fill("0.8");
  await page.getByLabel("冻结肢体", { exact: true }).selectOption("leftArm");
  await page.getByRole("button", { name: "冻结选区", exact: true }).click();
  await page.getByLabel("仅重生成选区内未冻结部分", { exact: true }).check();
  await page.screenshot({ path: path.join(output, "pose-editing.png") });
  await page.getByRole("button", { name: "导出 NPZ", exact: true }).click();
  await page.getByText(/已导出包含全身/).waitFor();
  const modelDir = path.resolve(
    "../runtime/new-ik-compat-0i22kj91/config/bbs/assets/models/star_kimodo_fk_corrected",
  );
  await page
    .locator("input[type=file]")
    .nth(1)
    .setInputFiles(
      ["model.bbs.json", "ASsteve.png"].map((n) => path.join(modelDir, n)),
    );
  await page.getByText(/模型已导入。/).waitFor();
  await page.getByRole("button", { name: "骨架适配", exact: true }).click();
  await page.getByRole("button", { name: "自动识别映射", exact: true }).click();
  assert.notEqual(
    await page.getByLabel("映射 Hips", { exact: true }).inputValue(),
    "",
  );
  assert.notEqual(
    await page.getByLabel("映射 LeftForeArm", { exact: true }).inputValue(),
    "",
  );
  await page.screenshot({ path: path.join(output, "rig-editor.png") });
  await page
    .getByRole("button", { name: "校验并保存适配", exact: true })
    .click();
  await page.locator(".rig-dialog").waitFor({ state: "hidden" });
  await page.locator(".motion-card").first().click();
  await page.getByRole("button", { name: "聚焦选中 F", exact: true }).click();
  await page.getByRole("button", { name: "播放", exact: true }).click();
  await page.waitForTimeout(800);
  await page.getByRole("button", { name: "暂停", exact: true }).click();
  await page.waitForTimeout(400);
  assert.equal((await draft()).actors.at(-1).rig.enabled, true);
  assert((await draft()).actors.at(-1).clipId);
  await page.screenshot({ path: path.join(output, "retarget-preview.png") });
  await page
    .getByRole("button", { name: "完整旧版 Kimodo", exact: true })
    .click();
  await page
    .locator('iframe[title="完整旧版 Kimodo"]')
    .waitFor({ timeout: 15000 });
  const iframe = page.locator('iframe[title="完整旧版 Kimodo"]');
  const iframeUrl = await iframe.getAttribute("src");
  await page
    .getByRole("button", { name: "Studio 编辑工作区", exact: true })
    .click();
  assert.equal(await iframe.count(), 1);
  assert.equal(await iframe.getAttribute("src"), iframeUrl);
  assert.deepEqual(errors, []);
  fs.writeFileSync(
    path.join(output, "report.json"),
    JSON.stringify(
      { passed: true, errors, legacy: iframeUrl, project: await draft() },
      null,
      2,
    ),
  );
  console.log(
    "Pose editing, marker drag, root, freeze, export, Cubic mapping/retarget and persistent legacy workspace passed.",
  );
} catch (e) {
  console.error(e, errors);
  process.exitCode = 1;
} finally {
  await browser.close();
}
