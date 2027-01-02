# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#      https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Run: python -B -m unittest discover -s scripts -p test_source_distribution_licenses.py."""

import contextlib
import importlib.util
import io
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import unittest
import zipfile
from unittest import mock


PREFIX = "apache-nullaway-1.0-incubating-src"


SPEC = importlib.util.spec_from_file_location(
    "create_source_distribution", Path(__file__).with_name("create_source_distribution.py"))
assert SPEC is not None and SPEC.loader is not None
creator = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(creator)

GENERATION_SPEC = importlib.util.spec_from_file_location(
    "check_license_generation", Path(__file__).with_name("check_license_generation.py"))
assert GENERATION_SPEC is not None and GENERATION_SPEC.loader is not None
generation = importlib.util.module_from_spec(GENERATION_SPEC)
GENERATION_SPEC.loader.exec_module(generation)


def read_member(archive: tarfile.TarFile, name: str) -> bytes:
    """Read an expected file member, asserting that it has extractable contents."""
    member = archive.extractfile(f"{PREFIX}/{name}")
    assert member is not None
    with member:
        return member.read()


class SourceTestCase(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="test-source-distribution-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.licenses = self.root / "build/licenses/source"
        self.output = self.root / f"build/distributions/{PREFIX}.tar.gz"
        self.project_license = b"Apache License\r\nVersion 2.0, January 2004\r\n"
        self.write("DISCLAIMER", b"Apache NullAway is undergoing incubation at the ASF.\n")
        self.write("LICENSE.txt", self.project_license)
        self.generated = {
            "LICENSE.txt": b"Generated Apache license\r\nSource inclusions under MIT\n",
            "NOTICE": b"Generated source notice\n",
            "licenses/example/source-1/LICENSE": b"Original upstream MIT\r\n\x00\xff",
            "licenses/example/source-1/NOTICE": b"Original upstream notice\n",
        }
        for name, data in self.generated.items():
            self.write(self.licenses / name, data)

    def write(self, name, data):
        """Create a disposable fixture, including binary legal text."""
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        return path

    def run_main(self, epoch=None, *, allow_dirty=False):
        """Run the public CLI entry with a temporary root and deterministic environment."""
        environment = dict(os.environ)
        environment.pop("SOURCE_DATE_EPOCH", None)
        if epoch is not None:
            environment["SOURCE_DATE_EPOCH"] = epoch
        stdout, stderr = io.StringIO(), io.StringIO()
        with mock.patch.object(creator, "ROOT", self.root), mock.patch.dict(os.environ, environment, clear=True):
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                arguments = ["--licenses", str(self.licenses), "--output", str(self.output)]
                if allow_dirty:
                    arguments.append("--allow-dirty")
                status = creator.main(arguments)
        return status, stdout.getvalue(), stderr.getvalue()

    def mock_index(self, records=(), *, raw=None, disclaimer=True):
        """Mock Git queries while retaining repository and clean-tree validation."""
        records = list(records)
        if disclaimer:
            records.append((b"100644", b"0", b"DISCLAIMER"))
        if raw is None:
            raw = b"".join(mode + b" " + b"0" * 40 + b" " + stage + b"\t" + name + b"\0"
                           for mode, stage, name in records)

        def query(command, **kwargs):
            """Keep the index fixture separate from the other Git responses."""
            if "rev-parse" in command:
                return os.fsencode(self.root) + b"\n"
            if "status" in command:
                return b""
            self.assertIn("ls-files", command)
            return raw

        return mock.patch.object(creator.subprocess, "check_output", side_effect=query)


class ValidationTests(SourceTestCase):
    def test_index_parser_preserves_tabs_newlines_and_spaces(self):
        name = b"name with spaces\tand\nnewline.txt"
        with self.mock_index([(b"100644", b"0", name)]):
            self.assertEqual({os.fsdecode(name): "100644", "DISCLAIMER": "100644"}, creator.tracked_files(self.root))

    def test_rejects_unsafe_git_member_paths(self):
        for name in (b"../escape", b"a/../escape", b"/absolute", b"C:/absolute", b"a\\b",
                     b"a//b", b"./file", b"a/./b", b"file/", b"", b"a:stream"):
            with self.subTest(name=name), self.mock_index([(b"100644", b"0", name)]):
                status, _, stderr = self.run_main()
                self.assertEqual(1, status)
                self.assertIn("Unsafe archive path", stderr)
                self.assertFalse(self.output.exists())

    def test_rejects_nonzero_stages_even_for_replaced_root_license(self):
        for stage in (b"1", b"2", b"3"):
            with self.subTest(stage=stage), self.mock_index([(b"100644", stage, b"LICENSE.txt")]):
                status, _, stderr = self.run_main()
                self.assertEqual(1, status)
                self.assertIn("Unmerged tracked file LICENSE.txt", stderr)

    def test_rejects_submodules_and_unsupported_git_modes(self):
        for mode in (b"160000", b"040000", b"100600"):
            with self.subTest(mode=mode), self.mock_index([(mode, b"0", b"component")]):
                status, _, stderr = self.run_main()
                self.assertEqual(1, status)
                self.assertIn("Unsupported Git mode", stderr)

    def test_rejects_malformed_and_duplicate_git_records(self):
        with self.mock_index(raw=b"not a staged record\0"):
            status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("Invalid git ls-files", stderr)
        with self.mock_index([(b"100644", b"0", b"file")] * 2):
            status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("Duplicate tracked path", stderr)

    def test_missing_tree_and_each_root_document_fail(self):
        with self.mock_index([]):
            for name, data in self.generated.items():
                if name not in {"LICENSE.txt", "NOTICE"}:
                    continue
                path = self.licenses / name
                path.unlink()
                status, _, stderr = self.run_main()
                self.assertEqual(1, status)
                self.assertIn(f"Missing generated {path}", stderr)
                path.write_bytes(data)
            shutil.rmtree(self.licenses)
            status, _, stderr = self.run_main()
            self.assertEqual(1, status)
            self.assertIn("Missing or symlinked generated legal tree", stderr)
        self.assertFalse(self.output.exists())

    def test_empty_or_whitespace_license_fails(self):
        with self.mock_index([]):
            for data in (b"", b" \r\n\t", b"\xef\xbb\xbf\n"):
                self.write(self.licenses / "LICENSE.txt", data)
                status, _, stderr = self.run_main()
                self.assertEqual(1, status)
                self.assertIn("Empty generated LICENSE.txt", stderr)

    def test_missing_canonical_project_license_fails(self):
        (self.root / "LICENSE.txt").unlink()
        with self.mock_index([]):
            status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("Missing or non-regular project-only license", stderr)
        self.assertIn("LICENSE.txt", stderr)
        self.assertFalse(self.output.exists())

    def test_empty_canonical_project_license_fails_without_falling_back(self):
        for name in ("LICENSE.txt", "LICENSE-project.txt"):
            for data in (b"", b" \r\n\t", b"\xef\xbb\xbf\n"):
                with self.subTest(name=name, data=data), self.mock_index([]):
                    self.write("LICENSE.txt", self.project_license)
                    self.write(name, data)
                    status, _, stderr = self.run_main()
                    self.assertEqual(1, status)
                    self.assertIn("Empty project-only license", stderr)
                    self.assertIn(name, stderr)
                    self.assertFalse(self.output.exists())

    def test_non_regular_preserved_license_fails_without_falling_back(self):
        (self.root / "LICENSE-project.txt").mkdir()
        with self.mock_index([]):
            status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("Missing or non-regular project-only license", stderr)
        self.assertIn("LICENSE-project.txt", stderr)
        self.assertFalse(self.output.exists())

    def test_generated_preserved_license_is_rejected(self):
        self.write(self.licenses / "LICENSE-project.txt", b"Rendered text must not override canonical base")
        with self.mock_index([]):
            status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("Generated legal tree must not contain", stderr)
        self.assertIn("LICENSE-project.txt", stderr)
        self.assertFalse(self.output.exists())

    def test_exact_generated_tracked_collision_fails(self):
        name = "licenses/example/source-1/LICENSE"
        self.write(name, b"Tracked license must not be overwritten")
        with self.mock_index([(b"100644", b"0", name.encode())]):
            status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn(f"collide with tracked source paths: {name}", stderr)
        self.assertFalse(self.output.exists())

    def test_file_directory_collisions_in_either_direction_fail(self):
        for name in ("licenses", "LICENSE.txt/child", "LICENSE-project.txt/child",
                     "licenses/example/source-1/LICENSE/child"):
            with self.subTest(name=name), self.mock_index([(b"100644", b"0", name.encode())]):
                status, _, stderr = self.run_main()
                self.assertEqual(1, status)
                self.assertIn("Archive path collision", stderr)
                self.assertFalse(self.output.exists())

    def test_unsafe_symlink_placeholder_targets_fail(self):
        for target in (b"../escape", b"/absolute", b"C:/windows", b"a\\b", b"", b"bad\x00target"):
            self.write("link", target)
            with self.subTest(target=target), self.mock_index([(b"120000", b"0", b"link")]):
                status, _, stderr = self.run_main()
                self.assertEqual(1, status)
                self.assertIn("Unsafe symlink target", stderr)
                self.assertFalse(self.output.exists())

    def test_symlink_chain_cannot_escape_through_ancestor_targets(self):
        links = {"a": b".", "b": b"a/..", "c": b"b/.."}
        records = []
        for name, target in links.items():
            # Each target passes the old lexical-only check in isolation.
            self.assertEqual(target.decode(), creator.validate_link(name, target.decode()))
            self.write(name, target)
            records.append((b"120000", b"0", name.encode()))
        with self.mock_index(records):
            status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("Unsafe symlink target for b", stderr)
        self.assertIn("traverses an archived symlink", stderr)
        self.assertFalse(self.output.exists())

    def test_rejects_cycles_forward_references_and_case_insensitive_link_traversal(self):
        for links in ({"a": b"a"}, {"a": b"b", "b": b"a"},
                      {"dir/a": b"../b", "b": b"dir/a"},
                      {"a": b"z/..", "z": b"."},
                      {"a": b".", "b": b"A/.."},
                      {"a": b"LICENSE.txt", "b": b"a"}):
            with self.subTest(links=links):
                records = []
                for name, target in links.items():
                    self.write(name, target)
                    records.append((b"120000", b"0", name.encode()))
                with self.mock_index(records):
                    status, _, stderr = self.run_main()
                self.assertEqual(1, status)
                self.assertIn("traverses an archived symlink", stderr)
                self.assertFalse(self.output.exists())

    def test_direct_claude_and_sibling_links_remain_valid(self):
        self.write("AGENTS.md", b"Project instructions")
        self.write("dir/file.txt", b"Sibling contents")
        links = {"CLAUDE.md": b"AGENTS.md", "dir/sibling": b"file.txt",
                 "other/cousin": b"../dir/file.txt", "dir/legal": b"../NOTICE",
                 "parent": b".", "other/root": b"../."}
        records = [(b"100644", b"0", b"AGENTS.md"), (b"100644", b"0", b"dir/file.txt")]
        for name, target in links.items():
            self.write(name, target)
            records.append((b"120000", b"0", name.encode()))
        with self.mock_index(records):
            status, _, stderr = self.run_main()
        self.assertEqual(0, status, stderr)
        with tarfile.open(self.output, "r:gz") as archive:
            for name, target in links.items():
                member = archive.getmember(f"{PREFIX}/{name}")
                self.assertTrue(member.issym())
                self.assertEqual(target.decode(), member.linkname)

    def test_actual_symlink_reads_readlink_without_os_symlink_permission(self):
        link = self.write("link", b"placeholder content should not be used")
        original = Path.is_symlink
        with self.mock_index([(b"120000", b"0", b"link")]), mock.patch.object(
                Path, "is_symlink", lambda path: path == link or original(path)), mock.patch.object(
                creator.os, "readlink", return_value="LICENSE.txt") as readlink:
            status, _, stderr = self.run_main()
        self.assertEqual(0, status, stderr)
        readlink.assert_called_once_with(link)
        with tarfile.open(self.output, "r:gz") as archive:
            self.assertTrue(archive.getmember(f"{PREFIX}/link").issym())
            self.assertEqual("LICENSE.txt", archive.getmember(f"{PREFIX}/link").linkname)

    def test_generated_symlink_is_rejected_without_os_symlink_permission(self):
        link = self.licenses / "NOTICE"
        original = Path.is_symlink
        with self.mock_index([]), mock.patch.object(
                Path, "is_symlink", lambda path: path == link or original(path)):
            status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("Symlink in generated legal tree", stderr)

    def test_missing_tracked_file_is_not_silently_omitted(self):
        with self.mock_index([(b"100644", b"0", b"missing")]):
            status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("Expected regular working-tree file", stderr)

    def test_regular_index_mode_does_not_follow_working_tree_symlink(self):
        path = self.write("source", b"placeholder")
        original = Path.is_symlink
        with self.mock_index([(b"100644", b"0", b"source")]), mock.patch.object(
                Path, "is_symlink", lambda candidate: candidate == path or original(candidate)):
            status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("Expected regular working-tree file", stderr)

    def test_invalid_source_date_epoch_is_actionable(self):
        for epoch in ("not-a-number", "-1", "4294967296"):
            with self.subTest(epoch=epoch), self.mock_index([]):
                status, _, stderr = self.run_main(epoch)
                self.assertEqual(1, status)
                self.assertIn("Source distribution failed", stderr)
                self.assertNotIn("Traceback", stderr)

    def test_git_failure_is_actionable(self):
        error = subprocess.CalledProcessError(128, ["git"], stderr=b"fatal: not a git repository")
        with mock.patch.object(creator.subprocess, "check_output", side_effect=error):
            status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("Cannot inspect source repository: fatal: not a git repository", stderr)

    def test_rejects_non_incubating_or_invalid_archive_names(self):
        for name in ("apache-nullaway-1.0-src.tar.gz", "source.tar.gz",
                     "apache-nullaway--incubating-src.tar.gz", "apache-nullaway-1:0-incubating-src.tar.gz"):
            with self.subTest(name=name), self.mock_index():
                self.output = self.output.with_name(name)
                status, _, stderr = self.run_main()
                self.assertEqual(1, status)
                self.assertIn("apache-nullaway-<version>-incubating-src.tar.gz", stderr)
                self.assertFalse(self.output.exists())

    def test_requires_tracked_regular_nonempty_disclaimer(self):
        with self.mock_index(disclaimer=False):
            status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("tracked regular DISCLAIMER", stderr)
        with self.mock_index([(b"120000", b"0", b"DISCLAIMER")], disclaimer=False):
            status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("tracked regular DISCLAIMER", stderr)
        for data in (None, b"", b" \n\t"):
            with self.subTest(data=data), self.mock_index():
                path = self.root / "DISCLAIMER"
                if data is None:
                    path.unlink()
                else:
                    path.write_bytes(data)
                status, _, stderr = self.run_main()
                self.assertEqual(1, status)
                self.assertIn("nonempty regular DISCLAIMER", stderr)
                self.assertFalse(self.output.exists())



@unittest.skipUnless(shutil.which("git"), "Git required for temporary repositories")
class GitArchiveTests(SourceTestCase):
    def setUp(self):
        super().setUp()
        environment = {key: value for key, value in os.environ.items() if not key.upper().startswith("GIT_")}
        environment.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull)
        patcher = mock.patch.dict(os.environ, environment, clear=True)
        patcher.start()
        self.addCleanup(patcher.stop)
        self.git("init", "--quiet")
        self.git("config", "core.autocrlf", "false")
        self.git("config", "core.symlinks", "false")
        self.git("config", "core.filemode", "false")
        self.track("DISCLAIMER", (self.root / "DISCLAIMER").read_bytes())

    def git(self, *arguments, data=None):
        """Use a disposable repository without user identity, hooks, or OS links."""
        return subprocess.check_output(["git", "--no-pager", *arguments], cwd=self.root, input=data,
                                       stderr=subprocess.STDOUT, env={**os.environ, "GIT_EDITOR": "true"})

    def track(self, name, data, mode="100644"):
        """Create a regular placeholder and set its Git mode independently of the OS."""
        self.write(name, data)
        if mode == "120000":
            oid = self.git("hash-object", "-w", "--stdin", data=data).decode().strip()
            self.git("update-index", "--add", "--cacheinfo", mode, oid, name)
        else:
            self.git("add", "--", name)
            self.git("update-index", "--chmod=+x" if mode == "100755" else "--chmod=-x", "--", name)
        self.git("-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                 "-c", "core.hooksPath=/dev/null", "commit", "--quiet", "--no-gpg-sign", "-m", "Fixture")

    def test_archive_uses_index_membership_modes_and_working_bytes(self):
        self.track("LICENSE.txt", self.project_license)
        self.track("NOTICE", b"Tracked root notice replaced")
        self.track("zeta.txt", b"Staged bytes")
        self.write("zeta.txt", b"Current unstaged bytes\r\n\x00\xff")
        self.track("scripts/run", b"#!/bin/sh\necho fixture\n", "100755")
        self.track("dir/link", b"../LICENSE.txt", "120000")
        self.write("dir/link", b"../NOTICE")  # Current placeholder, not the staged target.
        self.track("licenses/source/docs/LICENSE", b"Tracked source material")
        self.track("licenses/exceptions/component/LICENSE", b"Tracked exception")
        self.track("name with spaces.txt", b"NUL-delimited membership")
        self.write("untracked.txt", b"must not ship")
        self.write(".gradle/cache.bin", b"must not ship")
        self.write("build/distributions/old.tar.gz", b"must not ship")
        self.write("licenses/untracked/LICENSE", b"must not ship")
        original = Path.rglob

        def scoped_walk(path, pattern):
            """Forbid a source walk while allowing the generated legal tree walk."""
            self.assertEqual(self.licenses, path)
            return original(path, pattern)

        with mock.patch.object(Path, "rglob", scoped_walk):
            status, stdout, stderr = self.run_main(allow_dirty=True)
        self.assertEqual(0, status, stderr)
        expected = set(self.generated) | {"DISCLAIMER", "LICENSE-project.txt", "zeta.txt", "scripts/run", "dir/link",
                                        "licenses/source/docs/LICENSE",
                                        "licenses/exceptions/component/LICENSE", "name with spaces.txt"}
        self.assertIn(f"({len(expected)} files)", stdout)
        with tarfile.open(self.output, "r:gz") as archive:
            self.assertEqual([f"{PREFIX}/{name}" for name in sorted(expected)], archive.getnames())
            for name, data in self.generated.items():
                self.assertEqual(data, read_member(archive, name))
            self.assertEqual(self.project_license, read_member(archive, "LICENSE-project.txt"))
            self.assertEqual(b"Current unstaged bytes\r\n\x00\xff", read_member(archive, "zeta.txt"))
            self.assertEqual(0o755, archive.getmember(f"{PREFIX}/scripts/run").mode)
            self.assertEqual(0o644, archive.getmember(f"{PREFIX}/zeta.txt").mode)
            link = archive.getmember(f"{PREFIX}/dir/link")
            self.assertTrue(link.issym())
            self.assertEqual("../NOTICE", link.linkname)
            self.assertEqual(0, link.size)
            for member in archive.getmembers():
                self.assertEqual((0, 0, "", "", 0),
                                 (member.uid, member.gid, member.uname, member.gname, member.mtime))

    def test_preserved_project_license_prevents_documentation_terms_leaking_on_rearchive(self):
        self.track("LICENSE.txt", self.project_license)
        rendered = self.project_license + b"Documentation component: docs:theme:1 under MIT\n"
        self.write(self.licenses / "LICENSE.txt", rendered)
        status, _, stderr = self.run_main()
        self.assertEqual(0, status, stderr)
        first = self.output.read_bytes()
        self.assertFalse((self.root / "LICENSE-project.txt").exists())
        self.assertEqual(self.project_license, (self.root / "LICENSE.txt").read_bytes())
        with tarfile.open(self.output, "r:gz") as archive:
            self.assertEqual(rendered, read_member(archive, "LICENSE.txt"))
            canonical = read_member(archive, "LICENSE-project.txt")
            self.assertEqual(self.project_license, canonical)
            self.assertNotIn(b"Documentation", canonical)
            self.assertNotIn(b"MIT", canonical)
            # Simulate the root legal files of an extracted source release.
            for name in ("LICENSE.txt", "NOTICE", "LICENSE-project.txt"):
                self.write(name, read_member(archive, name))
        for tracked in (False, True):
            with self.subTest(canonical_tracked=tracked):
                if tracked:
                    self.track("LICENSE-project.txt", b"Staged stale license", "100755")
                    self.write("LICENSE-project.txt", canonical)
                status, _, stderr = self.run_main(allow_dirty=True)
                self.assertEqual(0, status, stderr)
                self.assertEqual(first, self.output.read_bytes())
                self.assertEqual(rendered, (self.root / "LICENSE.txt").read_bytes())
                self.assertEqual(canonical, (self.root / "LICENSE-project.txt").read_bytes())
                with tarfile.open(self.output, "r:gz") as archive:
                    self.assertEqual(1, archive.getnames().count(f"{PREFIX}/LICENSE-project.txt"))
                    self.assertEqual(0o644, archive.getmember(f"{PREFIX}/LICENSE-project.txt").mode)
                    self.assertEqual(canonical, read_member(archive, "LICENSE-project.txt"))

    def test_gzip_and_tar_are_deterministic_independent_of_filesystem_mtime_and_output_directory(self):
        self.track("file", b"working bytes")
        status, _, stderr = self.run_main()
        self.assertEqual(0, status, stderr)
        first = self.output.read_bytes()
        self.assertEqual(b"\0\0\0\0", first[4:8])
        os.utime(self.root / "file", (123456, 123456))
        self.output = self.root / "other-output-directory" / self.output.name
        status, _, stderr = self.run_main()
        self.assertEqual(0, status, stderr)
        self.assertEqual(first, self.output.read_bytes())

    def test_source_date_epoch_sets_all_record_and_gzip_timestamps(self):
        self.track("file", b"data")
        status, _, stderr = self.run_main("123456789")
        self.assertEqual(0, status, stderr)
        self.assertEqual(123456789, int.from_bytes(self.output.read_bytes()[4:8], "little"))
        with tarfile.open(self.output, "r:gz") as archive:
            self.assertTrue(all(member.mtime == 123456789 for member in archive.getmembers()))

    def test_default_rejects_staged_unstaged_and_deleted_tracked_files(self):
        self.track("source.txt", b"Committed source")
        for change in ("unstaged", "staged", "deleted", "added"):
            with self.subTest(change=change):
                if change == "added":
                    self.write("new.txt", b"Staged addition")
                    self.git("add", "--", "new.txt")
                elif change == "deleted":
                    (self.root / "source.txt").unlink()
                else:
                    self.write("source.txt", b"Uncommitted source")
                    if change == "staged":
                        self.git("add", "--", "source.txt")
                status, _, stderr = self.run_main()
                self.assertEqual(1, status)
                self.assertIn("uncommitted changes", stderr)
                self.assertFalse(self.output.exists())
                self.git("restore", "--staged", "--worktree", "--", ".")

    def test_extracted_tree_inside_another_repository_fails_even_with_allow_dirty(self):
        enclosing = self.root
        self.root = enclosing / "extracted"
        self.root.mkdir()
        for allow_dirty in (False, True):
            with self.subTest(allow_dirty=allow_dirty):
                status, _, stderr = self.run_main(allow_dirty=allow_dirty)
                self.assertEqual(1, status)
                self.assertIn("not the Git working-tree root", stderr)
                self.assertFalse(self.output.exists())

    def test_archive_extracts_into_only_its_named_directory(self):
        self.track("README.md", b"Source readme")
        self.track("scripts/run", b"#!/bin/sh\n", "100755")
        self.write("untracked.txt", b"Not part of the release")
        status, _, stderr = self.run_main()
        self.assertEqual(0, status, stderr)
        destination = self.root / "unpacked"
        destination.mkdir()
        (destination / "README.md").write_bytes(b"Do not overwrite")
        with tarfile.open(self.output, "r:gz") as archive:
            archive.extractall(destination, filter="data")
        self.assertEqual(b"Do not overwrite", (destination / "README.md").read_bytes())
        self.assertEqual({"README.md", PREFIX}, {path.name for path in destination.iterdir()})
        self.assertEqual(b"Source readme", (destination / PREFIX / "README.md").read_bytes())
        self.assertEqual((self.root / "DISCLAIMER").read_bytes(),
                         (destination / PREFIX / "DISCLAIMER").read_bytes())
        self.assertEqual(self.project_license, (destination / PREFIX / "LICENSE-project.txt").read_bytes())
        self.assertFalse((destination / PREFIX / "untracked.txt").exists())

    def test_actual_unmerged_index_is_rejected(self):
        oid = self.git("hash-object", "-w", "--stdin", data=b"base").decode().strip()
        line = f"100644 {oid} 1\tconflict\n".encode()
        self.git("update-index", "--index-info", data=line)
        status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("Unmerged tracked file conflict", stderr)

    def test_actual_gitlink_is_rejected(self):
        # Git accepts a syntactically valid object id for a gitlink without an object.
        self.git("update-index", "--add", "--cacheinfo", "160000", "1" * 40, "submodule")
        status, _, stderr = self.run_main()
        self.assertEqual(1, status)
        self.assertIn("Unsupported Git mode 160000", stderr)


class MaterialIntegrationTests(SourceTestCase):
    def setUp(self):
        super().setUp()
        self.write("NOTICE", b"ASF project notice")
        self.materials = {
            "errorProne": ("local.nullaway.source:error-prone-derived:2014", "error-prone-derived/NOTICE"),
            "nima": ("local.nullaway.source:nima-scanners:2025", "nima-scanners/LICENSE"),
            "pig": ("org.apache.pig.source:pig-helper:59ec4a3", "pig-helper/NOTICE"),
            "jabref": ("local.nullaway.source:jabref-examples:2026", "jabref-examples/LICENSE"),
            "brandon": ("local.nullaway.source:brandon-mintern:2017", "brandon-mintern/LICENSE"),
        }
        for key, (_, name) in self.materials.items():
            self.write(f"licenses/source/{name}", f"Original {key} attribution and terms\n".encode())

    def resources(self, keys):
        """Model rendered coordinates and retained originals, independently of Gradle maps."""
        resources = {"LICENSE.txt": self.project_license, "NOTICE": b"ASF project notice"}
        for key in sorted(keys):
            coordinate, name = self.materials[key]
            resources["LICENSE.txt"] += (coordinate + "\n").encode()
            group, artifact, version = coordinate.split(":")
            resources[f"licenses/{group}/{artifact}-{version}/{Path(name).name}"] = (
                self.root / "licenses/source" / name).read_bytes()
        return resources

    def write_modules(self):
        """Create both generated scopes and thin/source/Javadoc JAR fixtures."""
        for module, keys in {"nullaway": {"nima", "errorProne"}, "jmh": {"pig"}, "annotations": set()}.items():
            resources = self.resources(keys)
            for name, data in resources.items():
                self.write(f"{module}/build/licenses/project/{name}", data)
            for suffix in ("", "-sources", "-javadoc"):
                jar = self.root / module / "build/libs" / f"{module}-1{suffix}.jar"
                jar.parent.mkdir(parents=True, exist_ok=True)
                with zipfile.ZipFile(jar, "w") as archive:
                    for name, data in resources.items():
                        archive.writestr(f"META-INF/{name}", data)

    def test_expected_source_and_module_materials_pass(self):
        generation.check_materials(self.resources(self.materials), set(self.materials), "source", root=self.root)
        self.write_modules()
        generation.check_module_materials(self.root)

    def test_annotations_javadoc_accepts_exact_doclet_suffix_only(self):
        self.write_modules()
        jar = self.root / "annotations/build/libs/annotations-1-javadoc.jar"
        suffix = (b"\nJavadoc documentation assets: see the bundled legal files\n"
                  b"(paths relative to the archive root):\n"
                  b"- legal/ASSEMBLY_EXCEPTION\n"
                  b"- legal/LICENSE\n")
        with zipfile.ZipFile(jar, "w") as archive:
            archive.writestr("META-INF/LICENSE.txt", self.project_license + suffix)
            archive.writestr("META-INF/NOTICE", b"ASF project notice")
            archive.writestr("legal/LICENSE", b"JDK doclet license")
            archive.writestr("legal/ASSEMBLY_EXCEPTION", b"JDK assembly exception")
        generation.check_module_materials(self.root)

    def test_annotations_javadoc_rejects_foreign_materials_and_incorrect_suffix(self):
        self.write_modules()
        jar = self.root / "annotations/build/libs/annotations-1-javadoc.jar"
        suffix = (b"\nJavadoc documentation assets: see the bundled legal files\n"
                  b"(paths relative to the archive root):\n- legal/LICENSE\n")
        for extra_text, foreign_file, doclet_license in (
                (b"Unexpected dependency terms\n", False, "legal/LICENSE"),
                (b"", True, "legal/LICENSE"),
                (b"", False, "legal/DIFFERENT")):
            with self.subTest(extra_text=extra_text, foreign_file=foreign_file, doclet_license=doclet_license):
                with zipfile.ZipFile(jar, "w") as archive:
                    archive.writestr("META-INF/LICENSE.txt", self.project_license + extra_text + suffix)
                    archive.writestr("META-INF/NOTICE", b"ASF project notice")
                    archive.writestr(doclet_license, b"JDK doclet license")
                    if foreign_file:
                        archive.writestr("META-INF/licenses/unrelated/LICENSE", b"Third-party dependency")
                with self.assertRaisesRegex(AssertionError, "bytes differ|unexpected legal entry"):
                    generation.check_module_materials(self.root)

    def test_source_missing_each_inclusion_fails_independently(self):
        for omitted in self.materials:
            with self.subTest(omitted=omitted):
                resources = self.resources(set(self.materials) - {omitted})
                with self.assertRaisesRegex(AssertionError, "missing source material"):
                    generation.check_materials(resources, set(self.materials), "source", root=self.root)

    def test_coordinates_without_retained_original_text_fail(self):
        for key, (coordinate, name) in self.materials.items():
            with self.subTest(key=key):
                resources = self.resources(self.materials)
                group, artifact, version = coordinate.split(":")
                del resources[f"licenses/{group}/{artifact}-{version}/{Path(name).name}"]
                with self.assertRaisesRegex(AssertionError, "missing original terms/notice"):
                    generation.check_materials(resources, set(self.materials), "source", root=self.root)

    def test_missing_module_mappings_fail_even_when_jar_and_generated_tree_agree(self):
        self.write_modules()
        for module, key in (("nullaway", "nima"), ("nullaway", "errorProne"), ("jmh", "pig")):
            path = self.root / module / "build/licenses/project/LICENSE.txt"
            original = path.read_bytes()
            coordinate = self.materials[key][0].encode()
            path.write_bytes(original.replace(coordinate, b""))
            jar = self.root / module / "build/libs" / f"{module}-1.jar"
            with zipfile.ZipFile(jar, "w") as archive:
                archive.writestr("META-INF/LICENSE.txt", path.read_bytes())
                archive.writestr("META-INF/NOTICE", b"ASF project notice")
            with self.subTest(module=module, key=key), self.assertRaisesRegex(AssertionError, "missing source material"):
                generation.check_module_materials(self.root)
            path.write_bytes(original)
            self.write_modules()

    def test_correct_generated_tree_does_not_hide_broken_jar(self):
        for suffix in ("", "-sources", "-javadoc"):
            with self.subTest(suffix=suffix):
                self.write_modules()
                jar = self.root / "nullaway/build/libs" / f"nullaway-1{suffix}.jar"
                with zipfile.ZipFile(jar, "w") as archive:
                    archive.writestr("META-INF/LICENSE.txt", self.project_license)
                    archive.writestr("META-INF/NOTICE", b"ASF project notice")
                with self.assertRaisesRegex(AssertionError, "missing source material|bytes differ"):
                    generation.check_module_materials(self.root)

    def test_annotations_rejects_all_known_materials_extra_terms_and_legal_files(self):
        for key in self.materials:
            with self.subTest(key=key), self.assertRaisesRegex(AssertionError, "unrelated source material"):
                generation.check_materials(self.resources({key}), set(), "annotations", root=self.root)
        resources = self.resources(set())
        resources["LICENSE.txt"] += b"Unrelated documentation MIT terms"
        with self.assertRaisesRegex(AssertionError, "only the project license"):
            generation.check_materials(resources, set(), "annotations", root=self.root)
        resources = self.resources(set())
        resources["licenses/unknown/LICENSE"] = b"Unrelated third party"
        with self.assertRaisesRegex(AssertionError, "must not carry third-party"):
            generation.check_materials(resources, set(), "annotations", root=self.root)

    def test_prefixed_source_is_the_rebuild_root(self):
        with self.mock_index():
            status, _, stderr = self.run_main()
        self.assertEqual(0, status, stderr)
        extracted = generation.extract_source(self.output, self.root / "rebuild")
        self.assertEqual(self.root / "rebuild" / PREFIX, extracted)
        self.assertEqual(self.project_license, (extracted / "LICENSE-project.txt").read_bytes())
        # Rebuilt binaries must use the preserved project-only base even when
        # the extracted root LICENSE.txt contains documentation terms.
        generation.check_materials(self.resources(set()), set(), "annotations", root=extracted)

    def test_rebuild_rejects_unprefixed_members_before_extracting(self):
        self.output.parent.mkdir(parents=True)
        with tarfile.open(self.output, "w:gz") as archive:
            info = tarfile.TarInfo("README.md")
            info.size = 7
            archive.addfile(info, io.BytesIO(b"Outside"))
        sandbox = self.root / "rebuild"
        with self.assertRaisesRegex(AssertionError, "only members under"):
            generation.extract_source(self.output, sandbox)
        self.assertFalse(sandbox.exists())


class GenerationRegressionTests(SourceTestCase):
    def test_configuration_regressions_use_missing_runtime_and_exclusive_forced_versions(self):
        directory = self.root / "regressions"
        repository = directory / "repository"
        repository.mkdir(parents=True)
        with mock.patch.object(generation, "run_gradle") as run:
            generation.check_configuration_regressions(directory, repository, b"MIT fixture terms")
        self.assertEqual(4, run.call_count)
        listing = run.call_args_list[0]
        self.assertEqual("tasks", listing.kwargs["task"])
        self.assertEqual(("--all",), listing.kwargs["extra_args"])
        missing = listing.args[1].read_text(encoding="utf-8")
        self.assertIn(f"{generation.GROUP}:missing-runtime:1", missing)
        self.assertIn("exclusiveContent", missing)
        self.assertIn(repository.as_uri(), missing)
        self.assertFalse((repository / generation.GROUP.replace(".", "/") / "missing-runtime").exists())
        for call, group, artifact, version, reviewed in (
                (run.call_args_list[1], "org.ow2.asm", "asm", "9.11.2", "9.11.1"),
                (run.call_args_list[2], "com.google.code.findbugs", "jsr305", "3.0.3", "3.0.2")):
            with self.subTest(artifact=artifact):
                coordinate = f"{group}:{artifact}:{version}"
                init = call.args[1].read_text(encoding="utf-8")
                self.assertIn(f"includeModule('{group}', '{artifact}')", init)
                self.assertIn("target.configurations.named('runtimeClasspath')", init)
                self.assertIn(f"resolutionStrategy.force('{coordinate}')", init)
                self.assertIn(f"Unreviewed license exception version {coordinate}", call.kwargs["expected_error"])
                self.assertIn(f"{group}:{artifact}:{reviewed}", call.kwargs["expected_error"])
                self.assertIn("config/license-distributions.gradle", call.kwargs["expected_error"])
                self.assertIn("licenses/exceptions/", call.kwargs["expected_error"])
                artifact_dir = repository / group.replace(".", "/") / artifact / version
                self.assertIn("MIT License", (artifact_dir / f"{artifact}-{version}.pom").read_text())
                with zipfile.ZipFile(artifact_dir / f"{artifact}-{version}.jar") as archive:
                    self.assertEqual(b"MIT fixture terms", archive.read("META-INF/LICENSE"))
        self.assertEqual(("--configuration-cache", "--configuration-cache-problems=fail", "--rerun-tasks"),
                         run.call_args_list[3].kwargs["extra_args"])
        self.assertNotIn("expected_error", run.call_args_list[3].kwargs)

    def test_fixture_preserves_distinct_nested_legal_entries_and_metadata(self):
        repository = self.root / "repository"
        entries = {"META-INF/licenses/bundled-MIT.txt": b"Different bundled legal bytes",
                   "META-INF/NOTICE-extra": b"Extra notice"}
        arguments = (repository, generation.GROUP, "sample-legal", "1", b"Primary terms", "GPL-3.0-only")
        generation.fixture(*arguments, legal_entries=entries, license_url="https://www.gnu.org/licenses/gpl-3.0.html")
        directory = repository / generation.GROUP.replace(".", "/") / "sample-legal/1"
        jar = directory / "sample-legal-1.jar"
        first = jar.read_bytes()
        with zipfile.ZipFile(jar) as archive:
            self.assertEqual(b"Primary terms", archive.read("META-INF/LICENSE"))
            for name, data in entries.items():
                self.assertEqual(data, archive.read(name))
                self.assertEqual((2020, 1, 1, 0, 0, 0), archive.getinfo(name).date_time)
        pom = (directory / "sample-legal-1.pom").read_text()
        self.assertIn("<name>GPL-3.0-only</name>", pom)
        self.assertIn("<url>https://www.gnu.org/licenses/gpl-3.0.html</url>", pom)
        self.assertNotIn("opensource.org/license/mit", pom)
        generation.fixture(*arguments, legal_entries=dict(reversed(list(entries.items()))),
                           license_url="https://www.gnu.org/licenses/gpl-3.0.html")
        self.assertEqual(first, jar.read_bytes())

    def test_packaging_regressions_use_real_license_payload_and_restore_shadow(self):
        directory = self.root / "regressions"
        repository = directory / "repository"
        repository.mkdir(parents=True)
        gpl = b"GNU GENERAL PUBLIC LICENSE\nVersion 3, 29 June 2007\nMock canonical download"
        mit = b"MIT fixture terms"
        with mock.patch.object(generation.urllib.request, "urlopen") as download, mock.patch.object(
                generation, "run_gradle") as run:
            download.return_value.__enter__.return_value.read.return_value = gpl
            generation.check_packaging_regressions(directory, repository, mit)
        download.assert_called_once_with(generation.GPL_TEXT_URL, timeout=30)
        self.assertIn("/v3.27.0/text/GPL-3.0-only.txt", generation.GPL_TEXT_URL)
        self.assertEqual(3, run.call_count)
        policy, preservation, restore = run.call_args_list
        self.assertEqual(("Dependencies of license category", "are not allowed for BINARY artifacts",
                          "GPL-3.0-only", f"{generation.GROUP}:forbidden-gpl:1"), policy.kwargs["expected_error"])
        self.assertIn(f"{generation.GROUP}:forbidden-gpl:1", policy.args[1].read_text())
        entry = "META-INF/licenses/bundled-MIT.txt"
        self.assertEqual(":jar-infer:jar-infer-cli:shadowJar", preservation.kwargs["task"])
        self.assertEqual(("Unretained legal resource", f"{generation.GROUP}:unretained-legal:1", entry),
                         preservation.kwargs["expected_error"])
        self.assertIn(f"{generation.GROUP}:unretained-legal:1", preservation.args[1].read_text())
        self.assertEqual({"task": ":jar-infer:jar-infer-cli:shadowJar"}, restore.kwargs)
        self.assertEqual((directory / "restore-shadow.log",), restore.args)
        artifacts = repository / generation.GROUP.replace(".", "/")
        with zipfile.ZipFile(artifacts / "forbidden-gpl/1/forbidden-gpl-1.jar") as archive:
            self.assertEqual(gpl, archive.read("META-INF/LICENSE"))
        pom = (artifacts / "forbidden-gpl/1/forbidden-gpl-1.pom").read_text()
        self.assertIn("GPL-3.0-only", pom)
        self.assertIn("https://www.gnu.org/licenses/gpl-3.0.html", pom)
        with zipfile.ZipFile(artifacts / "unretained-legal/1/unretained-legal-1.jar") as archive:
            self.assertEqual(mit, archive.read("META-INF/LICENSE"))
            self.assertNotEqual(mit, archive.read(entry))
            self.assertTrue(archive.read(entry).endswith(mit))

    def test_shadow_restoration_runs_if_either_packaging_guard_regresses(self):
        directory = self.root / "regressions"
        repository = directory / "repository"
        repository.mkdir(parents=True)
        for failure in ("forbidden-gpl", "unretained-legal"):
            def regress(log, *args, **kwargs):
                """Simulate a failed guard assertion without executing Gradle."""
                if log.stem == failure:
                    raise AssertionError("Guard failed: " + failure)

            with self.subTest(failure=failure), mock.patch.object(generation.urllib.request, "urlopen") as download, mock.patch.object(
                    generation, "run_gradle", side_effect=regress) as run:
                download.return_value.__enter__.return_value.read.return_value = b"Mock canonical GPLv3"
                with self.assertRaisesRegex(AssertionError, "Guard failed: " + failure):
                    generation.check_packaging_regressions(directory, repository, b"MIT fixture terms")
                self.assertEqual(mock.call(directory / "restore-shadow.log", task=":jar-infer:jar-infer-cli:shadowJar"),
                                 run.call_args_list[-1])

    def test_gradle_runner_passes_options_root_and_timeout_without_launching_gradle(self):
        log = self.root / "tasks.log"
        init = self.root / "fixture.gradle"
        result = subprocess.CompletedProcess([], 0, "Tasks available")
        with mock.patch.object(generation.subprocess, "run", return_value=result) as run:
            generation.run_gradle(log, init, root=self.root, task="tasks", extra_args=("--all",))
        command = run.call_args.args[0]
        self.assertEqual(["tasks", "--console=plain", "--all", "--init-script", str(init)], command[-5:])
        self.assertEqual(self.root, run.call_args.kwargs["cwd"])
        self.assertEqual(120, run.call_args.kwargs["timeout"])
        self.assertEqual("Tasks available", log.read_text())

    def test_expected_failure_requires_nonzero_exit_and_every_diagnostic_fragment(self):
        expected = ("Unreviewed license exception version", "org.ow2.asm:asm:9.11.2",
                    "config/license-distributions.gradle", "licenses/exceptions/")
        complete = "\n".join(expected)
        cases = [(1, complete, True), (0, complete, False), (1, "Could not resolve dependency", False)]
        cases += [(1, "\n".join(fragment for fragment in expected if fragment != omitted), False)
                  for omitted in expected]
        for code, output, accepted in cases:
            with self.subTest(code=code, output=output), mock.patch.object(
                    generation.subprocess, "run", return_value=subprocess.CompletedProcess([], code, output)):
                log = self.root / "drift.log"
                if accepted:
                    generation.run_gradle(log, expected_error=expected)
                else:
                    with self.assertRaisesRegex(AssertionError, "Expected failure"):
                        generation.run_gradle(log, expected_error=expected)
                self.assertEqual(output, log.read_text())
        with mock.patch.object(generation.subprocess, "run", return_value=subprocess.CompletedProcess([], 1, "old error")):
            generation.run_gradle(self.root / "old.log", expected_error="old error")

    def test_source_evidence_removal_is_isolated_and_restored_on_success_or_failure(self):
        relative = "nullaway/src/main/java/com/uber/nullaway/fixserialization/scanners/OriginScanner.java"
        original = self.write("checkout/" + relative, b"Actual tracked scanner")
        extracted = self.root / "extracted"
        scanner = self.write(extracted / relative, b"Extracted Nima Karimipour scanner")
        for fails in (False, True):
            def observe_removal(*args, **kwargs):
                """Check the failure is requested from the altered copy, not the checkout."""
                self.assertFalse(scanner.exists())
                self.assertEqual(b"Actual tracked scanner", original.read_bytes())
                self.assertEqual(extracted, kwargs["root"])
                self.assertEqual("sourceLicenseDir", kwargs["task"])
                self.assertEqual(("--rerun-tasks",), kwargs["extra_args"])
                self.assertEqual(("Stale incorporated-source license nima", relative,
                                  "config/license-distributions.gradle"), kwargs["expected_error"])
                if fails:
                    raise AssertionError("Simulated missing guard")

            with self.subTest(fails=fails), mock.patch.object(generation, "ROOT", self.root / "checkout"), mock.patch.object(
                    generation, "run_gradle", side_effect=observe_removal):
                if fails:
                    with self.assertRaisesRegex(AssertionError, "Simulated missing guard"):
                        generation.check_source_evidence(extracted, self.root / "evidence.log")
                else:
                    generation.check_source_evidence(extracted, self.root / "evidence.log")
            self.assertEqual(b"Extracted Nima Karimipour scanner", scanner.read_bytes())
            self.assertEqual(b"Actual tracked scanner", original.read_bytes())

    def test_source_evidence_regression_rejects_actual_source_root(self):
        with mock.patch.object(generation, "ROOT", self.root), mock.patch.object(generation, "run_gradle") as run:
            with self.assertRaisesRegex(ValueError, "isolated extracted source tree"):
                generation.check_source_evidence(self.root, self.root / "evidence.log")
        run.assert_not_called()


if __name__ == "__main__":
    unittest.main()
