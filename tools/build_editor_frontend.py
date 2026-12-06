"""Apply localization and ordered GUI updates to NVIDIA Viser 1.0.16, then build offline."""
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile
ROOT = Path(__file__).resolve().parents[1]


def main():
    import viser
    from viser import _client_autobuild as build
    client = Path(viser.__file__).parent / "client"
    source = client / "src"
    shutil.copy2(ROOT / "tools/editor_frontend/Chinese.ts", source / "Chinese.ts")
    shutil.copy2(ROOT / "tools/editor_frontend/StableTimeline.ts", source / "StableTimeline.ts")
    # Chinese 3D constraint labels must not trigger Troika's CDN fallback.
    # This OFL subset includes ASCII and every localized constraint label.
    fonts = ROOT / "tools/editor_frontend/fonts"
    shutil.copy2(fonts / "NotoSansSC-EditorLabels.ttf", client / "public/NotoSansSC-EditorLabels.ttf")
    labels = source / "ThreeAssets.tsx"
    label_data = labels.read_text(encoding="utf-8")
    old_font = 'text.font = "./Inter-VariableFont_slnt,wght.ttf";'
    new_font = 'text.font = "./NotoSansSC-EditorLabels.ttf";'
    if new_font not in label_data:
        if old_font not in label_data: raise RuntimeError("Viser label font source changed")
        labels.write_text(label_data.replace(old_font,new_font),encoding="utf-8")
    changes = {
        "ControlPanel/Generated.tsx": [("const conf = viewer.useGui((state) => state.guiConfigFromUuid[props.guiUuid]);", "const rawConf = viewer.useGui((state) => state.guiConfigFromUuid[props.guiUuid]);\n  const conf = rawConf === undefined ? undefined : localizeGui(rawConf);")],
        "components/Dropdown.tsx": [("data={options}", "data={options.map(value => ({value, label: zh(value)}))}")],
        "components/ButtonGroup.tsx": [("{option}", "{zh(option)}")],
        "Modal.tsx": [("title={conf.title}", "title={zh(conf.title)}"), ('"aria-label": "Close"', '"aria-label": "关闭"')],
        "Titlebar.tsx": [("{props.text}", '{zh(props.text ?? "")}')],
        "ControlPanel/ControlPanel.tsx": [('connected ? "Connected" : "Connecting..."', 'zh(connected ? "Connected" : "Connecting...")'), ('label="Server"', 'label={zh("Server")}')],
        "MessageHandler.tsx": [("title: message.props.title,", "title: zh(message.props.title),"), ("message: message.props.body,", "message: zh(message.props.body),")],
        "timeline/draw.ts": [('ctx.fillText("Prompts",', 'ctx.fillText("提示词",'), ("ctx.fillText(track.name,", "ctx.fillText(zh(track.name),")],
    }
    for name, pairs in changes.items():
        path = source / name
        data = path.read_text(encoding="utf-8")
        if name == "ControlPanel/ControlPanel.tsx":
            data = data.replace('connected ? "已连接" : "正在连接…"', 'zh(connected ? "Connected" : "Connecting...")')
            data = data.replace('label="服务"', 'label={zh("Server")}')
        if name == "Titlebar.tsx":
            data = data.replace('{zh(props.text)}', '{zh(props.text ?? "")}')
        module = "../Chinese" if "/" in name else "./Chinese"
        symbols = "localizeGui" if name == "ControlPanel/Generated.tsx" else "zh"
        statement = f'import {{ {symbols} }} from "{module}";'
        if statement not in data:
            data = statement + "\n" + data
        for old, new in pairs:
            if new not in data:
                if old not in data: raise RuntimeError(f"Viser version mismatch: {name}: {old}")
                data = data.replace(old, new)
        path.write_text(data, encoding="utf-8")
    # Different GUI controls must not overwrite one another in the same 50 ms
    # throttle window. Keep the sender stable across renders, and flush pending
    # values before button actions so imports/save/load use the visible settings.
    patches = {
        "MessageHandler.tsx": [
            ('setTimeline(normalizeTimelineMessage(message));',
             'setTimeline(stabilizeTimeline(normalizeTimelineMessage(message)));'),
            # Removed scene nodes remain as undefined tombstones in Zustand.
            # A late attribute update must not resurrect a partial node without
            # its message/children, which breaks visibility traversal on restore.
            ('if (!(k in currentState)) {', 'if (currentState[k] === undefined) {'),
        ],
        "App.tsx": [
            ('dpr={fixedDpr ?? undefined}', 'dpr={fixedDpr ?? [1, 1.25]}'),
            ('const dpr = window.devicePixelRatio * (0.2 + 0.8 * factor);',
             'const dpr = Math.min(1.25, window.devicePixelRatio * (0.2 + 0.8 * factor));'),
        ],
        "WebsocketUtils.ts": [
            ('return makeThrottledMessageSender(viewer, throttleMilliseconds);',
             'return React.useMemo(\n    () => makeThrottledMessageSender(viewer, throttleMilliseconds),\n    [viewer, throttleMilliseconds],\n  );'),
            ('const preferredIdFields = [\n', 'const preferredIdFields = [\n      "uuid",\n'),
        ],
        "ControlPanel/Generated.tsx": [
            ('const messageSender = useThrottledMessageSender(50).send;',
             'const throttledSender = useThrottledMessageSender(50);\n  const messageSender: typeof throttledSender.send = (message) => {\n    throttledSender.flush();\n    throttledSender.send(message);\n    throttledSender.flush();\n  };'),
            ('    messageSender({\n      type: "GuiUpdateMessage",',
             '    throttledSender.send({\n      type: "GuiUpdateMessage",'),
        ],
    }
    for name, pairs in patches.items():
        path = source / name
        data = path.read_text(encoding="utf-8")
        if name == "MessageHandler.tsx" and 'from "./StableTimeline"' not in data:
            data = 'import { stabilizeTimeline } from "./StableTimeline";\n' + data
        for old, new in pairs:
            if new not in data:
                if old not in data:
                    raise RuntimeError(f"Viser version mismatch: {name}: {old}")
                data = data.replace(old, new)
        path.write_text(data, encoding="utf-8")
    node = "C:/Program Files/nodejs/node.exe"
    # Use Vite directly: upstream contains unrelated TypeScript errors.
    subprocess.run([node, str(client / "node_modules/vite/bin/vite.js"), "build"], cwd=client, check=True)
    build._write_last_built_src_hash(build._compute_src_hash(source))
    with zipfile.ZipFile(ROOT / "tools/editor_client_build.zip", "w", zipfile.ZIP_DEFLATED) as z:
        for path in sorted(build.build_dir.rglob("*")):
            if path.is_file(): z.write(path, path.relative_to(build.build_dir).as_posix())
    print("CHINESE_FRONTEND_BUILT", flush=True)


if __name__ == "__main__": main()
