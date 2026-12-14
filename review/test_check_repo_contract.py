#!/usr/bin/env python3
"""Tests for review/check-repo-contract.py.

Run:
    python3 -m unittest discover -s review -p 'test_check_repo_contract.py'
"""

import importlib.util
import tempfile
import unittest
from pathlib import Path

MODULE_PATH = Path(__file__).with_name("check-repo-contract.py")
SPEC = importlib.util.spec_from_file_location("check_repo_contract", MODULE_PATH)
contract = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(contract)
REPO = MODULE_PATH.parents[1]


class CommentStripperTest(unittest.TestCase):

    def test_cjk_in_string_is_visible(self):
        self.assertIn("中文", contract.strip_kotlin_comments('val label = "中文"'))

    def test_cjk_in_line_comment_is_ignored(self):
        self.assertNotIn("中文", contract.strip_kotlin_comments("// 中文注释\nval x = 1"))

    def test_cjk_in_block_comment_is_ignored(self):
        self.assertNotIn("中文", contract.strip_kotlin_comments("/* 中文 */ val x = 1"))

    def test_cjk_in_raw_string_is_visible(self):
        self.assertIn("中文", contract.strip_kotlin_comments('val label = """中文"""'))


class LinkTest(unittest.TestCase):

    def test_missing_local_target_is_reported(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "README.md").write_text("![x](missing.png)", encoding="utf-8")
            self.assertTrue(contract.missing_readme_targets(root))

    def test_existing_local_target_passes(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "README.md").write_text("![x](shot.png)", encoding="utf-8")
            (root / "shot.png").write_bytes(b"x")
            self.assertEqual([], contract.missing_readme_targets(root))


class PermissionTest(unittest.TestCase):

    def test_remove_marker_passes(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "app/src/main").mkdir(parents=True)
            (root / "app/src/main/AndroidManifest.xml").write_text(
                '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
                'xmlns:tools="http://schemas.android.com/tools">'
                '<uses-permission android:name="android.permission.INTERNET" tools:node="remove"/>'
                '</manifest>', encoding="utf-8")
            self.assertEqual([], [e for e in contract.permission_errors(root) if "INTERNET" in e])

    def test_plain_permission_is_reported(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "app/src/main").mkdir(parents=True)
            (root / "app/src/main/AndroidManifest.xml").write_text(
                '<manifest xmlns:android="http://schemas.android.com/apk/res/android">'
                '<uses-permission android:name="android.permission.INTERNET"/>'
                '</manifest>', encoding="utf-8")
            self.assertTrue(any("INTERNET" in e for e in contract.permission_errors(root)))


class RepositoryTest(unittest.TestCase):

    def test_current_tree_passes_every_check(self):
        self.assertEqual([], contract.cjk_violations(REPO))
        self.assertEqual([], contract.missing_readme_targets(REPO))
        self.assertEqual([], contract.permission_errors(REPO))
        self.assertEqual([], contract.build_errors(REPO))
        self.assertEqual([], contract.test_count_errors(REPO))
        self.assertEqual([], contract.toolchain_errors(REPO))
        self.assertEqual([], contract.tooling_errors(REPO))
        self.assertEqual([], contract.ci_errors(REPO))

    def test_version_tuple_orders_patch_levels(self):
        self.assertEqual((9, 5, 3), contract.version_tuple("9.5.3"))
        self.assertLess(contract.version_tuple("9.4.9"), contract.version_tuple("9.5.3"))


if __name__ == "__main__":
    unittest.main()
