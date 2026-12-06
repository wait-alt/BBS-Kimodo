import fs from "node:fs";
import path from "node:path";
import assert from "node:assert/strict";
import { PerspectiveCamera, Vector3 } from "three";
import { chromium } from "playwright";
const url = process.env.STUDIO_TEST_URL || "http://127.0.0.1:18091";
const output = path.resolve("../runtime/studio-validation/gizmo");
fs.mkdirSync(output, { recursive: true });
const browser = await chromium.launch({
  executablePath:
    "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
  headless: true,
  args: ["--enable-unsafe-swiftshader"],
});
try {
  const page = await browser.newPage({
    viewport: { width: 1700, height: 1050 },
  });
  const errors = [];
  page.on("pageerror", (e) => errors.push(String(e)));
  await page.goto(url);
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
  await page.waitForTimeout(1200);
  const draft = () =>
    page.evaluate(() =>
      JSON.parse(localStorage.getItem("kimodo-studio-draft-v1")),
    );
  const before = await draft(),
    root = new Vector3().fromArray(before.actors[0].edit.roots[0].position);
  const box = await page.getByTestId("viewport").boundingBox();
  const camera = new PerspectiveCamera(42, box.width / box.height, 0.01, 1000);
  camera.position.set(2.8, 1.9, 4.2);
  camera.lookAt(0, 0.95, 0);
  camera.updateMatrixWorld();
  const size =
    (root.distanceTo(camera.position) *
      1.9 *
      Math.tan((Math.PI * 42) / 360) *
      0.75) /
    4;
  const handle = root
    .clone()
    .add(new Vector3(0.4 * size, 0, 0))
    .project(camera);
  const x = box.x + ((handle.x + 1) * box.width) / 2,
    y = box.y + ((1 - handle.y) * box.height) / 2;
  await page.mouse.move(x, y);
  await page.mouse.down();
  await page.mouse.move(x + 70, y, { steps: 12 });
  await page.mouse.up();
  await page.waitForTimeout(500);
  const after = await draft();
  await page.screenshot({ path: path.join(output, "root-drag.png") });
  assert.equal(
    after.actors[0].edit.poses.length,
    0,
    "Root gizmo must not create full-body keys",
  );
  assert.equal(after.actors[0].edit.roots.length, 1);
  assert(
    Math.abs(after.actors[0].edit.roots[0].position[0] - root.x) > 0.02,
    "Dragging the root X handle must change the authored root",
  );
  assert.equal(after.actors[0].edit.roots[0].position[1], root.y);
  assert.deepEqual(errors, []);
  fs.writeFileSync(
    path.join(output, "report.json"),
    JSON.stringify(
      {
        passed: true,
        before: root.toArray(),
        after: after.actors[0].edit.roots[0].position,
        fullBodyKeys: 0,
        errors,
      },
      null,
      2,
    ),
  );
  console.log(
    "Actual root gizmo drag updates XZ without creating full-body constraints or changing height.",
  );
} finally {
  await browser.close();
}
