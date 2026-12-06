"""Live cross-process stores and compact BBS HTTP contracts."""
import copy
import json
from pathlib import Path
import tempfile
import threading
import unittest
from urllib.request import Request, urlopen
from urllib.error import HTTPError
from unittest.mock import patch

import numpy as np
from editor_exchange import exchange_peers
from editor_exports import ExportStore, control_server
from editor_imports import ImportStore
from test_editor_imports import fixture


class EditorExchangeChecks(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def test_other_process_receives_later_publications_with_original_ids(self):
        studio = ImportStore(self.root / "studio")
        legacy = ImportStore(self.root / "legacy", [studio.directory])
        another_process = ImportStore(studio.directory)
        self.assertEqual(legacy.list(), [])
        first = studio.publish(fixture())
        self.assertEqual(legacy.latest()[0], first)
        second_data = fixture()
        second_data['start_tick'] = 40
        second = another_process.publish(second_data)
        self.assertEqual(studio.latest()[0], second)
        self.assertEqual(legacy.latest()[0], second)
        self.assertEqual(legacy.get(first['id'])[0], first)
        self.assertEqual([r['id'] for r in legacy.list()], [second['id'], first['id']])

    def test_partial_corrupt_and_invalid_files_do_not_hide_valid_imports(self):
        store = ImportStore(self.root)
        valid = store.publish(fixture())
        folder = self.root / ('f' * 32)
        folder.mkdir()
        (folder / 'request.tmp').write_text('{}')
        self.assertEqual(store.latest()[0], valid)
        (folder / 'request.json').write_text('{')
        self.assertEqual(store.latest()[0], valid)
        bad = fixture()
        bad['source'] = dict(film_id='x', actor_id='y', start_tick=0, end_tick=10, range_sha256=None)
        (folder / 'request.json').write_text(json.dumps(bad))
        self.assertEqual(store.latest()[0], valid)
        self.assertEqual(ImportStore(self.root).latest()[0], valid)

    def test_custom_directories_remain_isolated(self):
        self.assertEqual(exchange_peers(self.root / 'isolated'), ([], []))
        exports, imports = exchange_peers(self.root / 'legacy-exports')
        self.assertEqual(exports, [self.root / 'bbs-exports'])
        self.assertEqual(imports, [self.root / 'bbs-imports'])

    def test_cross_editor_export_and_game_response_size(self):
        source = ExportStore(self.root / 'old')
        receiver = ExportStore(self.root / 'studio', [source.directory])
        self.assertIsNone(receiver.latest())
        motion = {'posed_joints': np.zeros((3, 77, 3)),
                  'global_rot_mats': np.broadcast_to(np.eye(3), (3, 77, 3, 3)).copy()}
        def convert(_src, dst, **_kw):
            Path(dst).write_text(json.dumps({'frames': [{'bones': {'Move_X': {'t': [0, 0, 0]}}} for _ in range(3)]}))
        with patch('editor_exports.convert_npz', convert):
            value = source.publish(motion, fps=30, metadata={'constraints': 'x' * 100000,
                'bbs_import': {'id': 'a' * 32}})
        self.assertEqual(receiver.matching(import_id='a' * 32), value)
        self.assertIsNone(receiver.matching(import_id='b' * 32))
        server = control_server(receiver, 0, 18080, ImportStore(self.root / 'imports'))
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            url = f'http://127.0.0.1:{server.server_port}'
            for path in ('/latest', '/exports?import_id=' + 'a' * 32):
                with urlopen(url + path) as response:
                    body = response.read()
                self.assertLess(len(body), 65536)
                self.assertEqual(json.loads(body)['motion_sha256'], value['motion_sha256'])
            self.assertEqual(receiver.latest()['generation']['constraints'], 'x' * 100000)
            bad = fixture()
            bad['source'] = dict(film_id='x', actor_id='y', start_tick=0, end_tick=10, range_sha256=[])
            with self.assertRaises(HTTPError) as error:
                urlopen(Request(url + '/imports', data=json.dumps(bad).encode()))
            self.assertEqual(error.exception.code, 400)
            with urlopen(url + '/health') as response:
                self.assertEqual(response.status, 200)
        finally:
            server.shutdown()
            server.server_close()
            thread.join(2)


if __name__ == '__main__':
    unittest.main()
