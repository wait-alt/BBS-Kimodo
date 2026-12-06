"""Portable Chinese contact report: no network, external libraries or motion edits."""
import html
import json
from pathlib import Path

from star_bridge import write_json


def number(value):
    return "—" if value is None else f"{value:.4f}"


def write_report(output, report):
    output = Path(output)
    if output.suffix.lower() != ".json":
        raise ValueError("Report output must end in .json")
    write_json(output, report)
    rows = []
    for side, title in (("left", "左脚端"), ("right", "右脚端")):
        for mode, label in (("any_point", "任一点接触"), ("ankle_point", "脚踝点接触"),
                            ("ankle_and_toe", "踝与趾同时接触"), ("toe_only", "仅脚趾接触")):
            data = report["target"][side]["support"][mode]
            values = ([str(data["labelled_samples"]), str(data["measured_edges"]),
                       number(data["duration_seconds"]), number(data["horizontal_path"]),
                       number(data["mean_horizontal_speed"]), number(data["max_interval_excursion"])]
                      if data is not None else ["未知"] * 6)
            rows.append("<tr><td>" + title + "</td><td>" + label + "</td>" +
                        "".join("<td>" + v + "</td>" for v in values) + "</tr>")
    segments = []
    for side, title in (("left", "左"), ("right", "右")):
        data = report["target"][side]["support"]["any_point"]
        if data:
            for s in data["segments"]:
                segments.append(f'<tr><td>{title}</td><td>{s["start_frame"]}–{s["end_frame"]}</td>'
                                f'<td>{s["start_tick"]:.3f}–{s["end_tick"]:.3f}</td>'
                                f'<td>{s["duration_seconds"]:.3f}</td><td>{s["horizontal_path"]:.4f}</td>'
                                f'<td>{s["net_horizontal_displacement"]:.4f}</td><td>{s["max_horizontal_excursion"]:.4f}</td>'
                                f'<td>{"不足 0.1 秒" if s["short_interval"] else "—"}</td></tr>')
    provenance = report.get("provenance", {})
    payload = json.dumps(report, ensure_ascii=True, allow_nan=False).replace("<", "\\u003c").replace("&", "\\u0026")
    title = html.escape(provenance.get("motion_filename", "接触诊断"))
    template = Path(__file__).with_name("contact_report.html").read_text(encoding="utf-8")
    document = template.replace("__TITLE__", title).replace("__SUMMARY_ROWS__", "".join(rows))
    document = document.replace("__SEGMENT_ROWS__", "".join(segments) or '<tr><td colspan="8">没有可用的接触区间</td></tr>')
    document = document.replace("__FRAME_MAX__", str(report["frames"] - 1)).replace("__DATA__", payload)
    correction = report.get("root_correction")
    section = ""
    if correction:
        state = {"applied": "已应用", "missing_contact_labels": "未应用：缺少接触标签",
                 "no_eligible_ankle_contact": "未应用：没有足够长的脚踝接触", "no_joint_improvement": "未应用：无法同时改善双脚"}.get(correction['status'], correction['status'])
        lines = []
        for side, name in (("left", "左脚"), ("right", "右脚")):
            b, a = correction['before'][side], correction['after'][side]
            lines.append(f'<p>{name}：接触期间平均水平速度 {number(b["mean_speed"])} → {number(a["mean_speed"])} 像素/秒；RMS 速度 {number(b["rms_speed"])} → {number(a["rms_speed"])} 像素/秒</p>')
        section = '<section class="card"><h2>根位移修正对比 · ' + html.escape(state) + '</h2>' + ''.join(lines) + \
            '<p>最大水平修正 ' + number(correction['max_offset_pixels']) + ' 像素；首尾偏移为零，骨骼旋转和高度保留。</p><p class="muted">尝试减少脚踝接触期间的水平滑移；不等于鞋底锁定或地形适配，也不保证每帧改善。下方曲线为修正步骤的输出；原动作另存。</p></section>'
    document = document.replace("__CORRECTION_SECTION__", section)
    section = ""
    transition = report.get("transition_diagnostics")
    if transition:
        rows = []
        for label, group, key, unit in (("根速度", "root", "peak_new_speed", "像素/秒"),
                                        ("根加速度", "root", "peak_join_and_new_acceleration", "像素/秒²")):
            values = [transition[mode][group][key] for mode in ("before", "after")]
            rows.append('<tr><td>' + label + '</td>' + ''.join(
                f'<td>{number(v["value"])} {unit} · tick {v["film_tick"]:.3f}</td>' for v in values) + '</tr>')
        for side, name in (("left", "左脚"), ("right", "右脚")):
            values = [transition[mode]["feet"][side] for mode in ("before", "after")]
            rows.append('<tr><td>' + name + '踝点支撑 RMS 速度</td>' + ''.join(
                '<td>' + number(v['transition_support_rms_speed']) + ' 像素/秒</td>' for v in values) + '</tr>')
            rows.append('<tr><td>' + name + '窗口内踝点支撑路径</td>' + ''.join(
                '<td>' + (number(v['transition_ankle_support']['horizontal_path']) + ' 像素 · ' +
                          str(v['transition_ankle_support']['measured_edges']) + ' 个有效相邻对'
                          if v['transition_ankle_support'] is not None else '未知／无窗口') + '</td>' for v in values) + '</tr>')
        section = '<section class="card" id="transition-section"><h2>续接过渡诊断 · 原始 AI 与过渡后对比</h2>' + \
            f'<p>接点 tick {transition["join_tick"]:.3f}；请求 {transition["requested_seconds"]:.3f} 秒；有效窗口 {transition["transition_frames"]} 帧。诊断不改写动作。</p>' + \
            '<p class="muted">包含末尾 3 帧历史、过渡窗口及其后 2 帧；关闭过渡时查看前 2 个新帧。横轴相对接点，阴影表示过渡窗口，窗口末帧保留原始 AI。加速度使用速度向量差，角速度使用骨骼整体旋转。峰值是测量结果，不是质量评分。</p>' + \
            '<div class="scroll"><table><thead><tr><th>窗口及退出区测量</th><th>原始 AI</th><th>过渡后</th></tr></thead><tbody>' + ''.join(rows) + '</tbody></table></div>' + \
            '<p><label for="transition-metric">曲线：</label><select id="transition-metric"><option value="root-speed">根速度（像素/秒）</option><option value="root-acceleration">根加速度（像素/秒²）</option><option value="angular-speed">骨骼角速度（度/秒）</option><option value="angular-acceleration">骨骼角加速度（度/秒²）</option><option value="left-foot">左脚端水平速度（像素/秒）</option><option value="right-foot">右脚端水平速度（像素/秒）</option></select> ' + \
            '<label for="transition-bone">骨骼：</label><select id="transition-bone"><option value="all">所有骨骼每个采样的最大值</option>' + \
            ''.join('<option value="' + html.escape(b, quote=True) + '">' + html.escape(b) + '</option>' for b in sorted(transition['after']['bones'])) + \
            '</select></p><p><span class="right">● 原始 AI</span>　<span class="left">● 过渡后</span></p><svg id="transition-chart" viewBox="0 0 1040 300" role="img" aria-label="续接过渡原始与处理后曲线"></svg><p id="transition-peak"></p>' + \
            '<p class="muted">踝点支撑只统计窗口内两个端点都有预测脚踝接触的新帧边；历史标签未知，不统计跨接缝支撑。仅脚趾接触不算脚踝支撑，无有效边时显示「—」。脚端是模型参考点，不能据此认定鞋底滑步。</p></section>'
    document = document.replace("__TRANSITION_SECTION__", section)
    output.with_suffix(".html").write_text(document, encoding="utf-8")


def summary(report):
    result = {"labels_available": report["label_info"]["available"], "motion_modified": False}
    for side in ("left", "right"):
        value = report["target"][side]["support"]["ankle_point"]
        result[side + "_ankle_contact_speed_pixels_per_second"] = None if value is None else value["mean_horizontal_speed"]
    if report.get("transition_diagnostics"):
        d = report["transition_diagnostics"]
        result["transition"] = {"pipeline_verified": d["pipeline_verified"], "frames": d["transition_frames"],
                                "root_peak_acceleration_pixels_per_second_squared": d["after"]["root"]["peak_join_and_new_acceleration"]["value"]}
    return result
