"""双库验收使用同一份脚本清单，每组测试独占一个空库。"""
from pathlib import Path
import os
import tempfile
import unittest
from unittest.mock import patch

import run_matrix


class MatrixTest(unittest.TestCase):
    def setUp(self):
        quiet = patch("builtins.print")
        quiet.start()
        self.addCleanup(quiet.stop)

    def test_each_suite_runs_once_per_backend(self):
        runs = []
        def run(command, **kwargs):
            self.assertFalse(any(k.startswith("PG") for k in kwargs["env"]))
            self.assertNotIn("FT_TEST_POSTGRES_URL", kwargs["env"])
            script, work, url, port, *extra = command
            self.assertTrue(Path(script).is_file())
            self.assertTrue(os.access(script, os.X_OK))
            runs.append((Path(script).name, str(work), url, port, extra))
            return 0

        with tempfile.TemporaryDirectory() as work, patch.dict(os.environ, {
            "PGHOSTADDR": "192.0.2.1", "PGSERVICE": "external",
            "FT_TEST_POSTGRES_URL": "postgresql://localhost/control_test",
        }), patch("verification_db.pg_query", return_value=[]), patch("subprocess.call", run):
            self.assertEqual(run_matrix.run(Path(work), True), 0)
        sqlite = [r[0] for r in runs if not r[4]]
        pg = [r[0] for r in runs if r[4] == ["pg"]]
        self.assertEqual(sqlite, pg)
        self.assertEqual(len(sqlite), len(set(sqlite)))
        self.assertIn("run-corpus.sh", sqlite)
        self.assertIn("cli-e2e.sh", sqlite)
        self.assertEqual(len({r[1] for r in runs}), len(runs))
        self.assertEqual(len({r[2] for r in runs}), len(runs))
        self.assertTrue(all(r[2].endswith("_test") and "control_test" not in r[2] for r in runs if r[4]))

    def test_refuse_missing_or_wrong_postgres_before_starting(self):
        with tempfile.TemporaryDirectory() as work, patch("subprocess.call") as invoke:
            for url in ("", "postgresql://localhost/ledger", "postgresql://example.org/ledger_test",
                        "postgresql://localhost/dbname=other_test"):
                with patch.dict(os.environ, FT_TEST_POSTGRES_URL=url), self.assertRaises(SystemExit):
                    run_matrix.run(Path(work), True)
            invoke.assert_not_called()

    def test_sqlite_paths_must_not_be_reinterpreted_as_urls(self):
        for directory in ("/tmp/%61", "/tmp/a?b", "/tmp/a#b"):
            with self.subTest(directory=directory), self.assertRaises(SystemExit):
                with run_matrix.temporary_database("sqlite", directory):
                    pass

    def test_failed_suite_fails_matrix(self):
        with tempfile.TemporaryDirectory() as work, patch("subprocess.call", return_value=1):
            self.assertNotEqual(run_matrix.run(Path(work), False), 0)


if __name__ == "__main__":
    unittest.main()
