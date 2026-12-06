// Synthetic glTF/GLB fixtures and an existing local BBS model, isolated from user projects.
import fs from "node:fs";
import path from "node:path";
import assert from "node:assert/strict";
import { BoxGeometry } from "three";
import { chromium } from "playwright";

const output = path.resolve("../runtime/studio-validation/models");
fs.mkdirSync(output, { recursive: true });
const geometry = new BoxGeometry(0.6, 1.5, 0.4);
const parts = [
  geometry.getAttribute("position").array,
  geometry.getAttribute("normal").array,
  geometry.getAttribute("uv").array,
  geometry.index.array,
];
let offset = 0;
const views = parts.map((array) => {
  const view = { buffer: 0, byteOffset: offset, byteLength: array.byteLength };
  offset += array.byteLength;
  return view;
});
const bin = Buffer.concat(
  parts.map((array) =>
    Buffer.from(array.buffer, array.byteOffset, array.byteLength),
  ),
);
const gltf = {
  asset: { version: "2.0", generator: "Kimodo isolated validation fixture" },
  scene: 0,
  scenes: [{ nodes: [0] }],
  nodes: [{ mesh: 0 }],
  buffers: [{ uri: "fixture.bin", byteLength: bin.length }],
  bufferViews: views,
  accessors: [
    {
      bufferView: 0,
      componentType: 5126,
      count: 24,
      type: "VEC3",
      min: [-0.3, -0.75, -0.2],
      max: [0.3, 0.75, 0.2],
    },
    { bufferView: 1, componentType: 5126, count: 24, type: "VEC3" },
    { bufferView: 2, componentType: 5126, count: 24, type: "VEC2" },
    { bufferView: 3, componentType: 5123, count: 36, type: "SCALAR" },
  ],
  meshes: [
    {
      primitives: [
        {
          attributes: { POSITION: 0, NORMAL: 1, TEXCOORD_0: 2 },
          indices: 3,
          material: 0,
        },
      ],
    },
  ],
  materials: [
    {
      pbrMetallicRoughness: {
        baseColorFactor: [0.3, 0.6, 0.9, 1],
        roughnessFactor: 0.7,
        metallicFactor: 0,
      },
    },
  ],
};
fs.writeFileSync(path.join(output, "fixture.gltf"), JSON.stringify(gltf));
fs.writeFileSync(path.join(output, "fixture.bin"), bin);
const embedded = structuredClone(gltf);
delete embedded.buffers[0].uri;
let json = Buffer.from(JSON.stringify(embedded));
json = Buffer.concat([json, Buffer.alloc((-json.length >>> 0) % 4, 32)]);
const header = Buffer.alloc(12);
header.writeUInt32LE(0x46546c67, 0);
header.writeUInt32LE(2, 4);
header.writeUInt32LE(28 + json.length + bin.length, 8);
const jsonHeader = Buffer.alloc(8);
jsonHeader.writeUInt32LE(json.length);
jsonHeader.writeUInt32LE(0x4e4f534a, 4);
const binHeader = Buffer.alloc(8);
binHeader.writeUInt32LE(bin.length);
binHeader.writeUInt32LE(0x004e4942, 4);
fs.writeFileSync(
  path.join(output, "fixture.glb"),
  Buffer.concat([header, jsonHeader, json, binHeader, bin]),
);
const browser = await chromium.launch({
  executablePath:
    "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
  headless: true,
  args: ["--enable-unsafe-swiftshader"],
});
const errors = [];
try {
  const page = await browser.newPage({
    viewport: { width: 1600, height: 1000 },
  });
  page.on("pageerror", (e) => errors.push(String(e)));
  page.on("console", (m) => {
    if (m.type() === "error") errors.push(m.text());
  });
  await page.goto(process.env.STUDIO_TEST_URL || "http://127.0.0.1:18091");
  const imports = [
    [
      "gltf",
      [path.join(output, "fixture.gltf"), path.join(output, "fixture.bin")],
    ],
    ["glb", [path.join(output, "fixture.glb")]],
    [
      "bbs",
      ["model.bbs.json", "ASsteve.png"].map((file) =>
        path.resolve(
          "../runtime/new-ik-compat-0i22kj91/config/bbs/assets/models/star_kimodo_fk_corrected",
          file,
        ),
      ),
    ],
  ];
  for (const [name, files] of imports) {
    await page.locator("input[type=file]").nth(1).setInputFiles(files);
    await page.getByText(/模型已导入。/).waitFor();
    await page.waitForTimeout(1200);
    assert.equal(await page.getByRole("alert").count(), 0);
    await page.getByRole("button", { name: "聚焦选中 F", exact: true }).click();
    await page.waitForTimeout(250);
    await page.screenshot({ path: path.join(output, name + ".png") });
    await page.getByRole("button", { name: "关闭消息", exact: true }).click();
  }
  assert.deepEqual(errors, []);
  fs.writeFileSync(
    path.join(output, "report.json"),
    JSON.stringify(
      {
        passed: true,
        formats: ["GLB", "glTF + external BIN", "BBS Cubic + PNG"],
        fbx: "loader wired; representative FBX fixture not available in this check",
        errors,
      },
      null,
      2,
    ),
  );
  console.log("STUDIO_MODEL_PREVIEW_OK");
} finally {
  await browser.close();
}
