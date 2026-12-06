import fs from "node:fs";
import path from "node:path";
import assert from "node:assert/strict";
import { BoxGeometry, Matrix4 } from "three";
import { chromium } from "playwright";

// A clearly isolated two-bone glTF fixture exercises the skinning loader, not animation quality.
const output = path.resolve("../runtime/studio-validation/rig-formats");
fs.mkdirSync(output, { recursive: true });
const g = new BoxGeometry(0.3, 1.5, 0.3),
  p = g.getAttribute("position");
const joints = new Uint16Array(p.count * 4),
  weights = new Float32Array(p.count * 4);
for (let i = 0; i < p.count; i++) {
  joints[i * 4] = p.getY(i) > 0 ? 1 : 0;
  weights[i * 4] = 1;
}
const inverse = Float32Array.from([
  ...new Matrix4().toArray(),
  ...new Matrix4().makeTranslation(0, -1, 0).toArray(),
]);
const arrays = [
  p.array,
  g.getAttribute("normal").array,
  g.index.array,
  joints,
  weights,
  inverse,
];
let offset = 0;
const views = arrays.map((a) => {
  const v = { buffer: 0, byteOffset: offset, byteLength: a.byteLength };
  offset += a.byteLength;
  return v;
});
const bin = Buffer.concat(
  arrays.map((a) => Buffer.from(a.buffer, a.byteOffset, a.byteLength)),
);
const gltf = {
  asset: { version: "2.0", generator: "Isolated Studio rig test" },
  scene: 0,
  scenes: [{ nodes: [0, 2] }],
  nodes: [
    { name: "Hips", children: [1] },
    { name: "Head", translation: [0, 1, 0] },
    { mesh: 0, skin: 0 },
  ],
  skins: [{ joints: [0, 1], inverseBindMatrices: 5 }],
  buffers: [{ uri: "isolated-rig.bin", byteLength: bin.length }],
  bufferViews: views,
  accessors: [
    {
      bufferView: 0,
      componentType: 5126,
      count: p.count,
      type: "VEC3",
      min: [-0.15, -0.75, -0.15],
      max: [0.15, 0.75, 0.15],
    },
    { bufferView: 1, componentType: 5126, count: p.count, type: "VEC3" },
    {
      bufferView: 2,
      componentType: 5123,
      count: g.index.count,
      type: "SCALAR",
    },
    { bufferView: 3, componentType: 5123, count: p.count, type: "VEC4" },
    { bufferView: 4, componentType: 5126, count: p.count, type: "VEC4" },
    { bufferView: 5, componentType: 5126, count: 2, type: "MAT4" },
  ],
  meshes: [
    {
      primitives: [
        {
          attributes: { POSITION: 0, NORMAL: 1, JOINTS_0: 3, WEIGHTS_0: 4 },
          indices: 2,
        },
      ],
    },
  ],
};
fs.writeFileSync(path.join(output, "isolated-rig.gltf"), JSON.stringify(gltf));
fs.writeFileSync(path.join(output, "isolated-rig.bin"), bin);
const browser = await chromium.launch({
  executablePath:
    "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
  headless: true,
  args: ["--enable-unsafe-swiftshader"],
});
const errors = [];
try {
  const page = await browser.newPage({
    viewport: { width: 1650, height: 1000 },
  });
  page.on("pageerror", (e) => errors.push(String(e)));
  page.on("console", (m) => {
    if (m.type() === "error") errors.push(m.text());
  });
  await page.goto(process.env.STUDIO_TEST_URL || "http://127.0.0.1:18091");
  const files = [
    [
      "gltf",
      [
        path.join(output, "isolated-rig.gltf"),
        path.join(output, "isolated-rig.bin"),
      ],
    ],
    [
      "bobj",
      [
        path.resolve(
          "../runtime/bbs-src-20261018/assets/bbs/assets/models/emoticons/steve/default.bobj",
        ),
      ],
    ],
  ];
  const results = [];
  for (const [format, inputs] of files) {
    await page.locator("input[type=file]").nth(1).setInputFiles(inputs);
    await page.getByText(/模型已导入。/).waitFor();
    await page.getByRole("button", { name: "骨架适配", exact: true }).click();
    await page
      .getByRole("button", { name: "自动识别映射", exact: true })
      .click();
    assert.notEqual(
      await page.getByLabel("映射 Hips", { exact: true }).inputValue(),
      "",
    );
    await page
      .getByRole("button", { name: "校验并保存适配", exact: true })
      .click();
    await page.locator(".rig-dialog").waitFor({ state: "hidden" });
    await page.locator(".motion-card").first().click();
    await page.getByRole("button", { name: "聚焦选中 F", exact: true }).click();
    await page.getByRole("button", { name: "播放", exact: true }).click();
    await page.waitForTimeout(650);
    await page.getByRole("button", { name: "暂停", exact: true }).click();
    await page.getByRole("button", { name: "关闭消息", exact: true }).click();
    await page.screenshot({ path: path.join(output, format + ".png") });
    const project = await page.evaluate(() =>
      JSON.parse(localStorage.getItem("kimodo-studio-draft-v1")),
    );
    const actor = project.actors.at(-1);
    assert(actor.rig.enabled && actor.clipId);
    results.push({ format, mapped: Object.keys(actor.rig.mapping).length });
  }
  assert.deepEqual(errors, []);
  fs.writeFileSync(
    path.join(output, "report.json"),
    JSON.stringify({ passed: true, results, errors }, null, 2),
  );
  console.log(
    "Skinned glTF and local BBS BOBJ import, mapping and motion playback passed.",
  );
} catch (e) {
  console.error(e, errors);
  process.exitCode = 1;
} finally {
  await browser.close();
}
