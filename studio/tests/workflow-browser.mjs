// Real pointer interaction tests in isolated storage; never uses a user's project.
import fs from "node:fs";
import path from "node:path";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { chromium } from "playwright";

const url = process.env.STUDIO_TEST_URL || "http://127.0.0.1:18091";
const output = path.resolve("../runtime/studio-validation/workflow");
fs.mkdirSync(output, { recursive: true });
const payload = execFileSync(
  path.resolve("../.venv-kimodo/Scripts/python.exe"),
  [
    "-B",
    "-c",
    "import json; from test_edit_range import request; p=request(ticks=20,actor='isolated-studio-workflow'); p['keyframe_indices']=[0,10,20,30]; print(json.dumps(p))",
  ],
  { cwd: path.resolve("../bridge") },
);
const imported = await fetch("http://127.0.0.1:8769/imports", {
  method: "POST",
  headers: { "Content-Type": "application/json" },
  body: payload,
});
assert.equal(imported.status, 201, await imported.text());
const browser = await chromium.launch({
  executablePath:
    "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
  headless: true,
  args: ["--enable-unsafe-swiftshader"],
});
const errors = [],
  checks = [];
const page = await browser.newPage({ viewport: { width: 1700, height: 1050 } });
page.on("pageerror", (e) => errors.push(String(e)));
page.on("console", (m) => {
  if (m.type() === "error") errors.push(m.text());
});
const button = (name) => page.getByRole("button", { name, exact: true });
const draft = async () => {
  await page.waitForTimeout(380);
  return page.evaluate(() =>
    JSON.parse(localStorage.getItem("kimodo-studio-draft-v1")),
  );
};
const actor = async () => (await draft()).actors[0];
const count = async (selector, n) => {
  await page.waitForFunction(
    ({ selector, n }) => document.querySelectorAll(selector).length === n,
    { selector, n },
  );
};
const ruler = () => page.locator(".native-time-ruler .ruler-area");
const pointAt = async (time) => {
  const box = await ruler().boundingBox();
  const pixels = await page
    .locator(".native-timeline-grid")
    .evaluate((el) =>
      parseFloat(getComputedStyle(el).getPropertyValue("--lane-pixels")),
    );
  return { x: box.x + time * pixels, y: box.y + 12 };
};
const scrub = async (from, to) => {
  const a = await pointAt(from),
    b = await pointAt(to);
  await page.mouse.move(a.x, a.y);
  await page.mouse.down();
  await page.mouse.move(b.x, b.y, { steps: 10 });
  await page.mouse.up();
  await page.waitForTimeout(100);
};
const cursor = async () =>
  parseFloat(await page.locator(".timecode").innerText());
const drag = async (element, x, y) => {
  const b = await element.boundingBox();
  assert(b);
  await page.mouse.move(b.x + b.width / 2, b.y + b.height / 2);
  await page.mouse.down();
  await page.mouse.move(x, y ?? b.y + b.height / 2, { steps: 12 });
  await page.mouse.up();
};
try {
  await page.goto(url);
  await button("生成动作").waitFor();
  await page.locator(".create-prompt-hint").click();
  assert.equal(await page.locator(".prompt-edit-dialog").count(), 0);
  assert.equal((await draft()).actors.length, 1);
  await page.getByLabel("动作描述", { exact: true }).fill("First action");
  await button("添加提示词条带").click();
  await page.getByLabel("动作描述", { exact: true }).fill("Second action");
  await count(".native-prompt-strip", 2);
  const strips = page.locator(".native-prompt-strip");
  await strips.nth(0).click();
  await strips.nth(1).click({ modifiers: ["Control"] });
  await page.getByLabel("动作描述", { exact: true }).fill("Shared text");
  assert.deepEqual(
    (await actor()).segments.map((s) => s.prompt),
    ["Shared text", "Shared text"],
  );
  await strips.nth(0).click({ button: "right" });
  await button("编辑提示词").click();
  await page
    .getByLabel("条带提示词", { exact: true })
    .fill("Shared dialog text");
  await button("完成").click();
  assert.equal(
    await page.getByLabel("动作描述", { exact: true }).inputValue(),
    "Shared dialog text",
  );
  await strips.nth(0).dblclick();
  await page.getByLabel("条带提示词", { exact: true }).fill("First");
  await button("完成").click();
  await strips.nth(1).dblclick();
  await page.getByLabel("条带提示词", { exact: true }).fill("Second");
  await button("完成").click();
  const last = await strips.nth(1).boundingBox();
  await drag(strips.nth(0), last.x + last.width * 0.85);
  assert.deepEqual(
    (await actor()).segments.map((s) => s.prompt),
    ["Second", "First"],
  );
  const edge = page.getByLabel("调整提示词 1 结束时间", { exact: true });
  await drag(edge, (await pointAt(3)).x);
  assert(Math.abs((await actor()).segments[0].end - 3) < 0.04);
  const duration = (await actor()).duration;
  await strips.nth(0).click({ button: "right" });
  await button("删除选中提示词条带").click();
  await count(".native-prompt-strip", 1);
  assert.equal((await actor()).duration, duration);
  await strips.nth(0).click({ button: "right" });
  await button("删除选中提示词条带").click();
  await count(".native-prompt-strip", 0);
  await page.getByLabel("动作描述", { exact: true }).fill("Recovered strip");
  await count(".native-prompt-strip", 1);
  checks.push(
    "empty creation; single motion segments; multi-edit; popup synchronization; reorder; resize; real deletion; restore after empty",
  );
  console.log("PROMPT_WORKFLOW_OK");

  await page
    .locator("input[type=file]")
    .first()
    .setInputFiles(
      path.resolve(
        "../runtime/studio-validation/data/jobs/e8e3d844c52a40919e9a683fb582e66c/motion.npz",
      ),
    );
  await page.getByText("动作已导入本地资源库", { exact: true }).waitFor();
  await scrub(0.1, 0.45);
  assert(Math.abs((await cursor()) - 0.45) < 0.02);
  const lane = page.locator('[data-track="poses"]');
  const p = await pointAt(0.45),
    b = await lane.boundingBox();
  await page.mouse.click(p.x, b.y + b.height / 2);
  await count(".key-marker.poses", 1);
  const captured = (await actor()).edit.poses[0];
  assert.equal(captured.rotations.length, 77);
  assert(
    captured.rotations.some(
      (q) => Math.abs(q[0]) + Math.abs(q[1]) + Math.abs(q[2]) > 0.05,
    ),
  );
  await drag(page.locator(".key-marker.poses"), (await pointAt(0.8)).x);
  assert(Math.abs((await actor()).edit.poses[0].time - 0.8) < 0.04);
  await scrub(0.1, 0.2);
  await page.keyboard.press("k");
  await count(".key-marker.poses", 2);
  await button("折叠所有轨道").click();
  await count(".key-marker.poses", 0);
  await scrub(0.1, 0.55);
  await button("快速创建全身关键帧 K").click();
  assert.equal((await actor()).edit.poses.length, 3);
  await button("展开所有轨道").click();
  await count(".key-marker.poses", 3);
  await page
    .locator(".track-grip")
    .nth(1)
    .dragTo(page.locator(".track-grip").nth(0));
  const order = await page.evaluate(
    () => JSON.parse(localStorage.getItem("kimodo-editor-timeline-view")).order,
  );
  assert.equal(order[0], "roots");
  checks.push(
    "current animated pose capture; click lane; K shortcut; marker dragging under cursor; folding and track order",
  );
  console.log("CONSTRAINT_WORKFLOW_OK");

  await button("放大时间轴").click();
  await button("放大时间轴").click();
  const scroll = page.locator(".native-timeline-scroll"),
    sb = await scroll.boundingBox();
  const left = await scroll.evaluate((el) => el.scrollLeft);
  await page.mouse.move(sb.x + sb.width * 0.7, sb.y + 90);
  await page.mouse.down({ button: "middle" });
  await page.mouse.move(sb.x + sb.width * 0.7 - 60, sb.y + 90, { steps: 8 });
  await page.mouse.up({ button: "middle" });
  assert((await scroll.evaluate((el) => el.scrollLeft)) > left + 40);
  await scrub(0.4, 0.85);
  assert(Math.abs((await cursor()) - 0.85) < 0.02);
  await drag(button("拖动播放光标"), (await pointAt(0.65)).x);
  assert(Math.abs((await cursor()) - 0.65) < 0.02);
  const line = page.locator(".native-playhead > i"),
    lb = await line.boundingBox();
  await page.mouse.move(lb.x + lb.width / 2, sb.y + 40);
  await page.mouse.down();
  await page.mouse.move((await pointAt(0.95)).x, sb.y + 40, { steps: 8 });
  await page.mouse.up();
  assert(Math.abs((await cursor()) - 0.95) < 0.02);
  await page.keyboard.press("ArrowLeft");
  const before = await cursor();
  await page.keyboard.press("ArrowLeft");
  assert(Math.abs(before - (await cursor()) - 1 / 29) < 0.002);
  await button("适配").click();
  await page.locator(".native-timeline-scroll").evaluate((el) => {
    el.scrollTop = 80;
  });
  assert(await button("拖动播放光标").isVisible());
  await page.locator(".native-timeline-scroll").evaluate((el) => {
    el.scrollTop = 0;
  });
  checks.push(
    "ruler continuous scrub; cursor head and line drag; zoomed time alignment; middle-button pan; stepping; sticky ruler",
  );
  console.log("CURSOR_WORKFLOW_OK");

  await button("BBS 回传").click();
  await page.getByLabel("BBS 导入约束方式").selectOption("mapped");
  await page.locator(".modal .project-choice").first().click();
  await page.getByText(/已载入 BBS 动作，并建立 4 个全身关键帧/).waitFor();
  await count(".key-marker.poses", 4);
  await count(".key-marker.roots", 4);
  const bbs = await actor(),
    bbsId = bbs.clipId;
  await page.getByLabel("工程名称").fill("Native workflow isolated acceptance");
  await button("保存工程").click();
  await page.getByText(/工程已保存/).waitFor();
  await page.reload();
  await button("生成动作").waitFor();
  await count(".key-marker.poses", 4);
  assert.equal((await actor()).clipId, bbsId);
  // Re-select through the lightweight library, where pose arrays are loaded on demand.
  const library = await (await fetch(url + "/api/motions")).json();
  assert.equal(library.find((r) => r.id === bbsId).hasInitialEdit, true);
  assert(!library.find((r) => r.id === bbsId).initialEdit);
  await page
    .locator(".motion-card")
    .filter({ hasText: "motion.npz" })
    .first()
    .click();
  await count(".key-marker.poses", 0);
  await page
    .locator(".motion-card")
    .filter({ hasText: "BBS 回传动作" })
    .first()
    .click();
  await count(".key-marker.poses", 4);
  assert.equal((await actor()).clipId, bbsId);
  checks.push(
    "BBS mapped import creates full-body/root constraints; save/reload; library re-selection restores initial constraints",
  );
  if (process.argv.includes("--generate")) {
    await button("添加提示词条带").click();
    await page
      .getByLabel("动作描述", { exact: true })
      .fill("A person raises their right hand.");
    await scrub(0.1, 14 / 30);
    await button("在光标处分段提示词").click();
    await page
      .getByLabel("动作描述", { exact: true })
      .fill("A person lowers their right hand.");
    assert.equal((await actor()).segments.length, 2);
    await page.getByLabel("生成步数", { exact: true }).fill("10");
    const response = page.waitForResponse(
      (r) => r.url() === url + "/api/jobs" && r.request().method() === "POST",
    );
    await button("生成动作").click();
    const submitted = await response;
    const value = await submitted.json();
    assert.equal(submitted.status(), 202, JSON.stringify(value));
    assert.equal(submitted.request().postDataJSON().request.segments.length, 2);
    await page.getByText(/已采用第一个候选/).waitFor({ timeout: 360000 });
    const result = await actor();
    assert.notEqual(result.clipId, bbsId);
    assert.equal(result.preview, true);
    assert.equal(result.appliedEditClipId, result.clipId);
    assert.equal(result.edit.poses.length, 4);
    assert.equal(result.segments.length, 2);
    const completed = await (await fetch(url + "/api/jobs/" + value.id)).json();
    assert.equal(completed.status, "complete");
    fs.writeFileSync(
      path.join(output, "real-generation.json"),
      JSON.stringify({ job: completed, project: await draft() }, null, 2),
    );
    checks.push(
      "real local inference: two timeline prompt segments plus BBS pose/root constraints, automatic adoption, editing state retained",
    );
  }
  await page.screenshot({ path: path.join(output, "native-workflow.png") });
  await page.setViewportSize({ width: 1280, height: 800 });
  await page.waitForTimeout(500);
  const timelineBox = await page
    .locator(".motion-editor-timeline")
    .boundingBox();
  assert(timelineBox.x + timelineBox.width <= 1280);
  await page.screenshot({ path: path.join(output, "compact-workflow.png") });
  assert.deepEqual(errors, []);
  fs.writeFileSync(
    path.join(output, "report.json"),
    JSON.stringify(
      { passed: true, checks, errors, project: await draft() },
      null,
      2,
    ),
  );
  console.log("NATIVE_WORKFLOW_OK", output);
} catch (e) {
  await page
    .screenshot({ path: path.join(output, "failure.png") })
    .catch(() => {});
  console.error(e, errors);
  process.exitCode = 1;
} finally {
  await browser.close();
}
