import { BufferGeometry, Float32BufferAttribute } from "three";

export interface Cube {
  size: number[];
  from: number[];
  origin?: number[];
  rotate?: number[];
  offset?: number;
  uvs?: number[] | Record<string, number[]>;
}

/** BBS pixel coordinates and per-face UV ordering, before scene orientation. */
export function cubicGeometry(cube: Cube, texture: number[]) {
  const [w, h, d] = cube.size,
    [x, y, z] = cube.from,
    inflate = cube.offset || 0;
  const a = x - inflate,
    b = x + w + inflate,
    c = y - inflate,
    e = y + h + inflate,
    f = z - inflate,
    g = z + d + inflate;
  let faces = cube.uvs;
  if (Array.isArray(faces)) {
    const [u, v] = faces,
      [fw, fh, fd] = [w, h, d].map(Math.floor);
    faces = {
      front: [u + fd, v + fd, u + fd + fw, v + fd + fh],
      right: [u, v + fd, u + fd, v + fd + fh],
      back: [u + 2 * fd + fw, v + fd, u + 2 * fd + 2 * fw, v + fd + fh],
      left: [u + fd + fw, v + fd, u + 2 * fd + fw, v + fd + fh],
      top: [u + fd, v, u + fd + fw, v + fd],
      bottom: [u + fd + fw, v + fd, u + fd + 2 * fw, v],
    };
  }
  const corners: Record<string, number[][]> = {
    front: [
      [b, c, f],
      [a, c, f],
      [a, e, f],
      [b, e, f],
    ],
    right: [
      [b, c, g],
      [b, c, f],
      [b, e, f],
      [b, e, g],
    ],
    back: [
      [a, c, g],
      [b, c, g],
      [b, e, g],
      [a, e, g],
    ],
    left: [
      [a, c, f],
      [a, c, g],
      [a, e, g],
      [a, e, f],
    ],
    top: [
      [b, e, f],
      [a, e, f],
      [a, e, g],
      [b, e, g],
    ],
    bottom: [
      [a, c, f],
      [b, c, f],
      [b, c, g],
      [a, c, g],
    ],
  };
  const positions: number[] = [],
    uvs: number[] = [];
  for (const [face, vertices] of Object.entries(corners)) {
    const uv = faces?.[face];
    if (!uv) continue;
    const [u1, v1, u2, v2] = uv;
    const points = [
      [u1, v1],
      [u2, v1],
      [u2, v2],
      [u1, v2],
    ];
    for (
      let i = 0;
      i < Math.round(((((uv[4] || 0) % 360) + 360) % 360) / 90);
      i++
    )
      points.unshift(points.pop()!);
    const order = face === "top" ? [1, 0, 3, 2] : [3, 2, 1, 0];
    for (const index of [0, 1, 2, 0, 2, 3]) {
      positions.push(...vertices[index]);
      const point = points[order[index]];
      uvs.push(point[0] / texture[0], 1 - point[1] / texture[1]);
    }
  }
  const geometry = new BufferGeometry();
  geometry.setAttribute("position", new Float32BufferAttribute(positions, 3));
  geometry.setAttribute("uv", new Float32BufferAttribute(uvs, 2));
  geometry.computeVertexNormals();
  return geometry;
}
