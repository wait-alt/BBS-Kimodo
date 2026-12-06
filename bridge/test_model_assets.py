import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from model_assets import BASE_REPO, LLAMA_REPO, MOTION_REPO, PEFT_REPO, REQUIRED, inspect_assets
from model_assets import NF4_FILES, NF4_REPO, NF4_REVISION, import_nf4


class AssetTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.revision = "a" * 40
        self.manifest = {"schema": "bbs-kimodo-models/1", "model": "kimodo-soma-rp-v1", "repositories": {}}
        for repo in REQUIRED:
            configuration = "config.yaml" if repo == MOTION_REPO else "config.json" if repo == BASE_REPO else "adapter_config.json"
            self.add_repo(repo, {configuration: b"{}", "model.safetensors": b"fixture-only"})
        self.save()

    def tearDown(self):
        self.directory.cleanup()

    def snapshot(self, repo):
        return self.root / "hub" / ("models--" + repo.replace("/", "--")) / "snapshots" / self.revision

    def add_repo(self, repo, files):
        snapshot = self.snapshot(repo)
        snapshot.mkdir(parents=True, exist_ok=True)
        refs = snapshot.parent.parent / "refs"
        refs.mkdir(exist_ok=True)
        (refs / "main").write_text(self.revision)
        records = {}
        for name, data in files.items():
            (snapshot / name).write_bytes(data)
            records[name] = {"size": len(data), "sha256": hashlib.sha256(data).hexdigest()}
        self.manifest["repositories"][repo] = {"revision": self.revision, "files": records}

    def save(self):
        (self.root / "manifest.json").write_text(json.dumps(self.manifest))

    def test_missing_manifest_and_empty_repo_rejected(self):
        (self.root / "manifest.json").unlink()
        self.assertFalse(inspect_assets(self.root)["weights_ready"])
        self.manifest["repositories"][MOTION_REPO]["files"] = {}
        self.save()
        self.assertFalse(inspect_assets(self.root)["weights_ready"])

    def test_partial_download_reports_required_login(self):
        (self.root / "manifest.json").unlink()
        (self.root / "download-progress.json").write_text(json.dumps({"pending": [LLAMA_REPO]}))
        result = inspect_assets(self.root)
        self.assertFalse(result["weights_ready"])
        self.assertIn("hf auth login", result["weights_error"])

    def test_complete_snapshot_checked_without_claiming_inference(self):
        result = inspect_assets(self.root, verify_hashes=True)
        self.assertTrue(result["weights_ready"])
        self.assertTrue(result["hashes_checked"])
        self.assertFalse(result["inference_verified"])

    def test_deleted_or_partial_weights_rejected(self):
        path = self.snapshot(MOTION_REPO) / "model.safetensors"
        path.write_bytes(b"partial")
        self.assertFalse(inspect_assets(self.root)["weights_ready"])
        path.unlink()
        self.assertFalse(inspect_assets(self.root)["weights_ready"])

    def test_hash_check_detects_same_size_corruption(self):
        path = self.snapshot(MOTION_REPO) / "model.safetensors"
        path.write_bytes(b"x" * path.stat().st_size)
        self.assertTrue(inspect_assets(self.root)["weights_ready"])
        self.assertFalse(inspect_assets(self.root, verify_hashes=True)["weights_ready"])

    def test_cache_revision_drift_rejected(self):
        (self.snapshot(MOTION_REPO).parent.parent / "refs/main").write_text("b" * 40)
        self.assertFalse(inspect_assets(self.root)["weights_ready"])

    def test_adapter_dependency_is_required(self):
        adapter = json.dumps({"base_model_name_or_path": LLAMA_REPO}).encode()
        self.add_repo(BASE_REPO, {"config.json": b"{}", "adapter_config.json": adapter,
                                  "adapter_model.safetensors": b"fixture-only"})
        self.save()
        self.assertFalse(inspect_assets(self.root)["weights_ready"])
        self.add_repo(LLAMA_REPO, {"config.json": b"{}", "model.safetensors": b"fixture-only"})
        self.save()
        self.assertTrue(inspect_assets(self.root, verify_hashes=True)["weights_ready"])

    def test_manifest_cannot_escape_snapshot_directory(self):
        self.manifest["repositories"][MOTION_REPO]["files"]["../escape"] = {"size": 1, "sha256": "a" * 64}
        self.save()
        self.assertFalse(inspect_assets(self.root)["weights_ready"])

    def nf4_archive(self, corrupt=False):
        data = {name: b"fixture-only" for name in NF4_FILES}
        data["config.json"] = json.dumps({"model_type": "llama", "hidden_size": 4096,
                                         "quantization_config": {"load_in_4bit": True, "bnb_4bit_quant_type": "nf4"}}).encode()
        data["llm2vec_config.json"] = b'{"pooling_mode": "mean"}'
        path = self.root / "encoder.zip"
        with zipfile.ZipFile(path, "w") as packed:
            for name, content in data.items():
                packed.writestr("kimodo-venv/llm2vec-model/" + name, content)
            packed.writestr("../unwanted.txt", "must not extract")
        return path, hashlib.sha256(data["model.safetensors"]).hexdigest()

    def test_nf4_import_uses_motion_snapshot_without_gated_llama(self):
        archive, sha = self.nf4_archive()
        (self.root / "manifest.json").replace(self.root / "download-progress.json")
        with patch("model_assets.NF4_WEIGHT_SHA", sha):
            report = import_nf4(self.root, archive)
            self.assertTrue(report["weights_ready"])
            self.assertEqual(report["text_encoder_backend"], "local-nf4")
            self.assertEqual(set(report["repositories"]), {MOTION_REPO})
            self.assertFalse(report["inference_verified"])
            self.assertEqual(report["text_encoder"]["source"], NF4_REPO)
            self.assertEqual(report["text_encoder"]["revision"], NF4_REVISION)
            self.assertTrue(import_nf4(self.root, archive)["weights_ready"])
            self.assertFalse((self.root / "unwanted.txt").exists())
            (self.root / "llm2vec-nf4/tokenizer.json").unlink()
            self.assertFalse(inspect_assets(self.root)["weights_ready"])

    def test_nf4_bad_checksum_does_not_replace_manifest(self):
        archive, _ = self.nf4_archive()
        original = (self.root / "manifest.json").read_bytes()
        with self.assertRaises(ValueError):
            import_nf4(self.root, archive)
        self.assertEqual((self.root / "manifest.json").read_bytes(), original)
        self.assertFalse((self.root / "llm2vec-nf4/model.safetensors.tmp").exists())

    def test_nf4_invalid_directory_and_configuration_rejected(self):
        archive, sha = self.nf4_archive()
        with patch("model_assets.NF4_WEIGHT_SHA", sha):
            import_nf4(self.root, archive)
            manifest = json.loads((self.root / "manifest.json").read_text())
            manifest["text_encoder"]["directory"] = "../outside"
            self.assertFalse(inspect_assets(self.root, manifest=manifest)["weights_ready"])
            manifest["text_encoder"]["directory"] = "llm2vec-nf4"
            config = self.root / "llm2vec-nf4/config.json"
            config.write_text(config.read_text().replace("4096", "2048"))
            self.assertFalse(inspect_assets(self.root, manifest=manifest)["weights_ready"])


if __name__ == "__main__":
    unittest.main()
