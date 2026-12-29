#!/usr/bin/env python3
"""Regression tests for restore-cache headroom eviction (standard library only)."""
import json
import os
import sys
import tempfile
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)


class RestoreHeadroomTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = self.tmp.name
        self.downloads = os.path.join(self.root, "downloads")
        os.makedirs(os.path.join(self.downloads, "manga"))
        self.restored = os.path.join(self.root, "restored.json")
        os.environ["SUWAYOMI_DOWNLOADS"] = self.downloads
        os.environ["SUWAYOMI_ARCHIVE_RESTORED"] = self.restored
        os.environ["SUWAYOMI_ARCHIVE_METRICS"] = os.path.join(self.root, "archive-metrics.json")
        os.environ["SUWAYOMI_ARCHIVE_STATE_LOCK"] = os.path.join(self.root, "state.lock")
        import archive_common as ac

        # Each test gets fresh paths; module-level defaults were read on first import.
        ac.DOWNLOADS = self.downloads
        ac.RESTORED_FILE = self.restored
        ac.METRICS_FILE = os.environ["SUWAYOMI_ARCHIVE_METRICS"]
        ac.STATE_LOCK = os.environ["SUWAYOMI_ARCHIVE_STATE_LOCK"]
        self.ac = ac

    def tearDown(self):
        self.tmp.cleanup()

    def _write(self, rel, size, mtime):
        path = os.path.join(self.downloads, rel)
        with open(path, "wb") as f:
            f.write(b"x" * size)
        os.utime(path, (mtime, mtime))
        return path

    def test_evicts_old_restored_only_and_keeps_fresh_download(self):
        now = time.time()
        old = self._write("manga/old.cbz", 2 * 1024 * 1024, now - 600)
        fresh = self._write("manga/fresh.cbz", 2 * 1024 * 1024, now)
        with open(self.restored, "w", encoding="utf-8") as f:
            json.dump(
                {
                    "manga/old.cbz": {"restored_at": int(now - 600), "chapter_id": 1},
                    "manga/fresh.cbz": {"restored_at": int(now - 600), "chapter_id": 2},
                },
                f,
            )
        free_before = self.ac._free_bytes(self.root)
        result_free = self.ac.ensure_restore_headroom(
            os.path.join(self.downloads, "new.cbz"),
            needed_bytes=free_before + 1024 * 1024,
            min_free_bytes=0,
        )
        with open(self.restored, "r", encoding="utf-8") as f:
            left = json.load(f)
        self.assertFalse(os.path.exists(old))
        self.assertTrue(os.path.exists(fresh))
        self.assertEqual(list(left.keys()), ["manga/fresh.cbz"])
        self.assertGreater(result_free, 0)
        with open(os.path.join(self.root, "archive-metrics.json"), "r", encoding="utf-8") as f:
            metrics = json.load(f)
        self.assertEqual(metrics["evictionsTotal"], 1)
        self.assertEqual(metrics["evictedChaptersTotal"], 1)
        self.assertGreater(metrics["evictedBytesTotal"], 0)

    def test_archive_metrics_restore_counter(self):
        self.ac.update_archive_metrics(lambda m: m.update({"restoresTotal": int(m.get("restoresTotal", 0)) + 1}))
        self.ac.update_archive_metrics(lambda m: m.update({"restoresTotal": int(m.get("restoresTotal", 0)) + 1}))
        with open(os.path.join(self.root, "archive-metrics.json"), "r", encoding="utf-8") as f:
            metrics = json.load(f)
        self.assertEqual(metrics["restoresTotal"], 2)
        self.assertIn("updatedAt", metrics)

    def test_skips_downloading_or_excluded_file(self):
        now = time.time()
        current = self._write("manga/current.cbz", 1024 * 1024, now - 60)
        with open(self.restored, "w", encoding="utf-8") as f:
            json.dump({"manga/current.cbz": {"restored_at": int(now - 60), "chapter_id": 3}}, f)
        free_before = self.ac._free_bytes(self.root)
        self.ac.ensure_restore_headroom(
            current,
            needed_bytes=free_before + 1024 * 1024,
            min_free_bytes=0,
            exclude_rel="manga/current.cbz",
        )
        self.assertTrue(os.path.exists(current))
        with open(self.restored, "r", encoding="utf-8") as f:
            self.assertIn("manga/current.cbz", json.load(f))


if __name__ == "__main__":
    unittest.main()
