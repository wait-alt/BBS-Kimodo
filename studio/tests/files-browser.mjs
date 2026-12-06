// Isolated test projects and downloads, never user project data.
import fs from "node:fs";
import path from "node:path";
import assert from "node:assert/strict";
import { chromium } from "playwright";
const url = process.env.STUDIO_TEST_URL || "http://127.0.0.1:18091";
const output = path.resolve("../runtime/studio-validation/files");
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
    viewport: { width: 1800, height: 1100 },
  });
  page.on("pageerror", (e) => errors.push(String(e)));
  page.on("console", (m) => {
    if (m.type() === "error") errors.push(m.text());
  });
  await page.goto(url);
  const draft = () =>
    page.evaluate(() =>
      JSON.parse(localStorage.getItem("kimodo-studio-draft-v1")),
    );
  const capture = async (name, button) => {
    const pending = page.waitForEvent("download", { timeout: 60000 });
    await page.getByRole("button", { name: button, exact: true }).click();
    const download = await pending;
    const target = path.join(output, name);
    await download.saveAs(target);
    return target;
  };
  await page
    .getByLabel("BVH 使用标准 T-pose（导入／导出）", { exact: true })
    .check();
  await page
    .locator("input[type=file]")
    .first()
    .setInputFiles(
      path.resolve(
        "../runtime/studio-validation/data/jobs/e8e3d844c52a40919e9a683fb582e66c/motion.npz",
      ),
    );
  await page.getByText("动作已导入本地资源库", { exact: true }).waitFor();
  await page
    .getByRole("button", { name: "＋ 水平根节点", exact: true })
    .click();
  const constraintsPath = await capture("constraints.json", "保存约束 JSON");
  const constraints = JSON.parse(fs.readFileSync(constraintsPath, "utf8"));
  constraints.edit.roots = [
    { time: 0, position: [0, 1, 0] },
    { time: 1, position: [0.3, 1, 0.2] },
  ];
  constraints.edit.denseRoot = true;
  fs.writeFileSync(constraintsPath, JSON.stringify(constraints));
  const validation = page.waitForResponse((r) =>
    r.url().endsWith("/api/constraints/validate"),
  );
  await page
    .locator(".edit-section input[type=file]")
    .setInputFiles(constraintsPath);
  assert.equal((await validation).status(), 200);
  await page
    .getByLabel("根节点使用稠密路径（连接已有根关键帧）", { exact: true })
    .waitFor();
  assert.equal(
    await page
      .getByLabel("根节点使用稠密路径（连接已有根关键帧）", { exact: true })
      .isChecked(),
    true,
  );
  const bvh = await capture("studio-export.bvh", "导出 BVH");
  assert(fs.readFileSync(bvh, "utf8").includes("MOTION"));
  await page.locator("input[type=file]").first().setInputFiles(bvh);
  await page.getByText("动作已导入本地资源库", { exact: true }).waitFor();
  await page
    .getByRole("button", { name: "＋ 全身关键帧", exact: true })
    .click();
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
  await page
    .getByRole("button", { name: "校验并保存适配", exact: true })
    .click();
  await page.locator(".rig-dialog").waitFor({ state: "hidden" });
  await page.locator(".motion-card").first().click();
  await page.getByRole("button", { name: "保存工程", exact: true }).click();
  await page.getByText(/工程已保存/).waitFor();
  await page.waitForTimeout(400);
  const before = await draft();
  const packagePath = await capture("roundtrip.kimodo-studio", "导出便携工程");
  await page.locator("input[type=file]").nth(2).setInputFiles(packagePath);
  await page
    .getByText("便携工程已导入为独立副本，模型与动作资源已恢复", {
      exact: true,
    })
    .waitFor();
  await page.waitForTimeout(500);
  const after = await draft();
  assert.notEqual(before.id, after.id);
  assert.equal(after.actors.length, 2);
  assert.equal(after.actors[1].model.files.length, 2);
  assert.equal(after.actors[1].rig.enabled, true);
  assert.notEqual(before.actors[0].clipId, after.actors[0].clipId);
  assert.equal(after.actors[0].edit.poses.length, 1);
  for (const actor of after.actors) {
    if (actor.clipId)
      assert.equal(
        (await page.request.get(url + "/api/motions/" + actor.clipId)).status(),
        200,
      );
    for (const file of actor.model?.files || [])
      assert.equal(
        (await page.request.get(url + "/api/assets/" + file.id)).status(),
        200,
      );
  }
  await page.waitForTimeout(1200);
  const video = await capture("viewport.webm", "导出视口视频");
  assert(fs.statSync(video).size > 1000);
  const bytes = fs.readFileSync(video).toString("base64");
  const metadata = await page.evaluate(async (data) => {
    const blob = await (await fetch("data:video/webm;base64," + data)).blob();
    const video = document.createElement("video");
    video.muted = true;
    video.src = URL.createObjectURL(blob);
    await new Promise((resolve, reject) => {
      video.onloadedmetadata = resolve;
      video.onerror = reject;
    });
    const result = {
      width: video.videoWidth,
      height: video.videoHeight,
      duration: video.duration,
    };
    URL.revokeObjectURL(video.src);
    return result;
  }, bytes);
  assert(metadata.width > 0 && metadata.height > 0);
  await page.screenshot({ path: path.join(output, "workspace.png") });
  assert.deepEqual(errors, []);
  fs.writeFileSync(
    path.join(output, "report.json"),
    JSON.stringify(
      {
        passed: true,
        errors,
        video: metadata,
        project: after.id,
        packageBytes: fs.statSync(packagePath).size,
      },
      null,
      2,
    ),
  );
  console.log(
    "Constraint JSON, dense-root state, BVH, portable project with model assets, and playable WebM passed.",
  );
} catch (e) {
  console.error(e, errors);
  process.exitCode = 1;
} finally {
  await browser.close();
}
