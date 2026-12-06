import { expect, it } from "vitest";
import { cubicGeometry } from "../src/cubic";

it("keeps BBS pixel-space bounds and outward normals before scene conversion", () => {
  const g = cubicGeometry(
    { from: [-4, 2, -3], size: [8, 12, 6], offset: 0.2, uvs: [0, 0] },
    [64, 64],
  );
  g.computeBoundingBox();
  expect(g.boundingBox!.min.toArray()).toEqual(
    expect.arrayContaining([
      expect.closeTo(-4.2, 5),
      expect.closeTo(1.8, 5),
      expect.closeTo(-3.2, 5),
    ]),
  );
  const normal = g.getAttribute("normal");
  expect(normal.getZ(0)).toBe(-1);
  expect(normal.getX(6)).toBe(1);
  expect(g.getAttribute("position").count).toBe(36);
  g.dispose();
});
it("honors omitted faces, mirrored UV rectangles and quarter-turn rotations", () => {
  const g = cubicGeometry(
    { from: [0, 0, 0], size: [1, 1, 1], uvs: { front: [8, 0, 0, 8, 90] } },
    [8, 8],
  );
  expect(g.getAttribute("position").count).toBe(6);
  const uv = g.getAttribute("uv");
  expect([uv.getX(0), uv.getY(0)]).toEqual([0, 0]);
  g.dispose();
});
