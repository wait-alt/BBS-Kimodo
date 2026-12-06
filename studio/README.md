# Kimodo Studio

Independent local web editor, first functional alpha. React + TypeScript + Three.js;
the Python service reuses the existing offline inference worker.

Run `Start-Studio.cmd` from the repository root. Default UI: `http://127.0.0.1:18090`;
BBS compatibility listener: `8768`. Runtime users need no Node.js installation.

Development: `npm ci`, `npm test`, `npm run build`. Start `bridge/studio_server.py`
with the existing Kimodo Python environment. `npm run dev` proxies the API to 18090.

The supported flow is generate → select/compare → save/reopen → export. Imported
models are static reference assets in this milestone. Rig adaptation, pose keys,
per-limb freezes, range regeneration, BOBJ and legacy-project migration are pending.

See `../docs/Kimodo-Studio-0.1.0-alpha.1.md` for usage, storage, validation and limits.
