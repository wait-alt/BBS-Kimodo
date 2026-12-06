"""Replay one real AI NPZ with multiple transition settings, without new inference."""
import argparse
import copy
import hashlib
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'bridge'))
from continuation import convert_continuation
from star_bridge import write_json


def check(job, output, diagnostics=False):
    job, output = Path(job).resolve(), Path(output).resolve()
    output.mkdir(parents=True, exist_ok=True)
    history_path, npz = job / 'continuation.json', job / 'motion.npz'
    history = json.loads(history_path.read_text(encoding='utf-8'))
    hashes = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in (history_path, npz)}
    cases = []
    for name, seconds in (('disabled', 0), ('short', .1), ('default', 10/30), ('custom', .8), ('maximum', 2)):
        data = copy.deepcopy(history); data['transition_seconds'] = seconds
        path = output / (name + '.json')
        clip = convert_continuation(npz, data, path)
        raw = json.loads(path.with_suffix('.raw.json').read_text(encoding='utf-8'))
        report = clip['continuation']['report']; info = report['transition']; count = info['frames']
        assert count == (0 if seconds == 0 else min(len(clip['frames']), max(2, int(seconds*30+.5))))
        assert clip['frames'][max(0, count-1):] == raw['frames'][max(0, count-1):]
        assert data['frames'] == history['frames']
        if count:
            assert report['join_root_distance_pixels'] <= 2.0001
            assert max(report['join_rotation_delta_degrees'].values()) <= 10.0001
        diagnostic_result = {}
        if diagnostics:
            from contact_diagnostics import diagnose
            history_copy = output / (name + '.history.json')
            write_json(history_copy, data)
            contact_path = path.with_suffix('.contacts.json')
            diagnostic = diagnose(npz, path, contact_path, history=history_copy)['transition_diagnostics']
            assert diagnostic['pipeline_verified'] and diagnostic['transition_frames'] == count
            if count == 0:
                assert diagnostic['before'] == diagnostic['after']
            diagnostic_result = {'diagnostics_report': contact_path.name,
                                 'pipeline_verified': True,
                                 'root_peak_acceleration_before': diagnostic['before']['root']['peak_join_and_new_acceleration'],
                                 'root_peak_acceleration_after': diagnostic['after']['root']['peak_join_and_new_acceleration']}
        cases.append({'name': name, **info, 'raw_tail_exactly_preserved': True,
                      'root_distance_pixels': report['join_root_distance_pixels'],
                      'max_rotation_step_degrees': max(report['join_rotation_delta_degrees'].values()), **diagnostic_result})
    assert hashes == {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in (history_path, npz)}
    report = {'schema': 'bbs-kimodo-transition-replay/1', 'new_ai_inference': False,
              'source_files_sha256': hashes, 'source_job': job.name,
              'history_and_npz_unchanged': True, 'transition_diagnostics_verified': diagnostics,
              'in_game_visual_verified': False, 'cases': cases}
    write_json(output / 'report.json', report)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--job', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--diagnostics', action='store_true', help='Replay and verify continuation dynamics/contact reports too')
    args = parser.parse_args()
    check(args.job, args.output, args.diagnostics)
