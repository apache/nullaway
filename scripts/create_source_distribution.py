#!/usr/bin/env python3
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

"""Archive Git-tracked working-tree sources and generated source legal resources.

Git's index supplies membership and modes, not file contents. Only the generated
legal directory is walked. Root LICENSE.txt and NOTICE are replaced by its files.
The project-only license is preserved as LICENSE-project.txt for release rebuilds,
preferring an existing root LICENSE-project.txt over root LICENSE.txt.

A clean tracked tree is required by default. Retain the Python writer to overlay
generated legal files and control SOURCE_DATE_EPOCH and gzip headers consistently
across Git versions, without requiring git archive --add-file support. Contents
are clean checkout bytes (including checkout line endings); index modes interpret
Git-for-Windows symlink placeholders. --allow-dirty is for development only;
release archives must use the default clean-tree check.
"""

import argparse
import gzip
import io
import os
import re
from pathlib import Path, PurePosixPath
import subprocess
import sys
import tarfile


ROOT = Path(__file__).resolve().parents[1]


def safe_path(name):
    """Reject noncanonical or platform-dependent archive member paths."""
    if (not name or "\0" in name or "\\" in name or ":" in name
            or any(part in {"", ".", ".."} for part in name.split("/"))
            or PurePosixPath(name).is_absolute()):
        raise ValueError(f"Unsafe archive path: {name!r}")
    return name


def git_output(root, arguments):
    """Run a read-only Git query with an actionable failure message."""
    try:
        return subprocess.check_output(
            ["git", "--no-optional-locks", *arguments], cwd=root, stderr=subprocess.PIPE)
    except subprocess.CalledProcessError as error:
        detail = error.stderr.decode("utf-8", errors="replace").strip()
        raise ValueError(f"Cannot inspect source repository: {detail}") from error


def validate_repository(root):
    """Do not accidentally use the index of an extracted tree's enclosing repo."""
    top = git_output(root, ["rev-parse", "--show-toplevel"])
    if Path(os.fsdecode(top).rstrip("\r\n")).resolve() != root:
        raise ValueError(f"Source root {root} is not the Git working-tree root; "
                         "cannot package an extracted source tree using an enclosing repository")


def archive_prefix(output):
    """Derive the single extraction directory from the Incubator archive name."""
    if not re.fullmatch(r"apache-nullaway-[A-Za-z0-9][A-Za-z0-9._+-]*-incubating-src\.tar\.gz", output.name):
        raise ValueError("Source archive name must be apache-nullaway-<version>-incubating-src.tar.gz")
    return output.name[:-len(".tar.gz")]


def tracked_files(root):
    """Read stage-zero regular/symlink entries, failing closed on conflicts/gitlinks."""
    try:
        output = subprocess.check_output(
            ["git", "ls-files", "--stage", "-z"], cwd=root, stderr=subprocess.PIPE)
    except subprocess.CalledProcessError as error:
        detail = error.stderr.decode("utf-8", errors="replace").strip()
        raise ValueError(f"Cannot list tracked source files: {detail}") from error
    files = {}
    for record in output.split(b"\0"):
        if not record:
            continue
        try:
            metadata, raw_name = record.split(b"\t", 1)
            mode, _object_id, stage = metadata.decode("ascii").split()
        except (ValueError, UnicodeError) as error:
            raise ValueError(f"Invalid git ls-files --stage record: {record!r}") from error
        name = safe_path(os.fsdecode(raw_name))
        if stage != "0":
            raise ValueError(f"Unmerged tracked file {name}: index stage {stage}; resolve conflicts first")
        if mode not in {"100644", "100755", "120000"}:
            raise ValueError(f"Unsupported Git mode {mode} for {name}; submodules are not supported")
        if name in files:
            raise ValueError(f"Duplicate tracked path: {name}")
        files[name] = mode
    return files


def generated_files(directory):
    """Load a scoped generated tree, never following links outside that tree."""
    if not directory.is_dir() or directory.is_symlink():
        raise ValueError(f"Missing or symlinked generated legal tree: {directory}; generate source licenses first")
    reserved = directory / "LICENSE-project.txt"
    if reserved.exists() or reserved.is_symlink():
        raise ValueError(f"Generated legal tree must not contain {reserved}; "
                         "LICENSE-project.txt is preserved from the project root")
    files = {}
    for path in sorted(directory.rglob("*")):
        if path.is_symlink():
            raise ValueError(f"Symlink in generated legal tree: {path}")
        if path.is_file():
            files[safe_path(path.relative_to(directory).as_posix())] = path.read_bytes()
        elif not path.is_dir():
            raise ValueError(f"Unsupported generated legal file: {path}")
    for name in ("LICENSE.txt", "NOTICE"):
        if name not in files:
            raise ValueError(f"Missing generated {directory / name}; generate source licenses first")
    if not files["LICENSE.txt"].decode("utf-8-sig").strip():
        raise ValueError(f"Empty generated LICENSE.txt in {directory}")
    return files


def check_collisions(names):
    """Reject file/directory ancestor collisions before creating any output."""
    for name in names:
        for parent in PurePosixPath(name).parents:
            if parent.as_posix() in names:
                raise ValueError(f"Archive path collision: {parent} is both a file and a directory for {name}")


def project_license(root):
    """Read the project-only base, preferring the preserved copy in extracted releases."""
    path = root / "LICENSE-project.txt"
    if not path.exists() and not path.is_symlink():
        path = root / "LICENSE.txt"
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Missing or non-regular project-only license {path}; "
                         "provide root LICENSE-project.txt or original project-only LICENSE.txt")
    data = path.read_bytes()
    if not data.decode("utf-8-sig").strip():
        raise ValueError(f"Empty project-only license {path}; provide the original project-only license")
    return data


def create_archive(root, licenses, output, epoch, *, allow_dirty=False):
    """Write sorted deterministic tar/gzip records with index modes and current bytes."""
    root = root.resolve()
    prefix = archive_prefix(output)
    validate_repository(root)
    tracked = tracked_files(root)
    if not allow_dirty and git_output(root, ["status", "--porcelain=v1", "-z", "--untracked-files=no"]):
        raise ValueError("Tracked source tree has uncommitted changes; commit or restore them before "
                         "packaging a release (development only: --allow-dirty)")
    generated = generated_files(licenses)
    generated["LICENSE-project.txt"] = project_license(root)
    tracked = {name: mode for name, mode in tracked.items()
               if name not in {"LICENSE.txt", "NOTICE", "LICENSE-project.txt"}}
    collisions = tracked.keys() & generated.keys()
    if collisions:
        raise ValueError(f"Generated legal files collide with tracked source paths: {', '.join(sorted(collisions))}")
    names = tracked.keys() | generated.keys()
    check_collisions(names)
    if "DISCLAIMER" not in tracked or tracked["DISCLAIMER"] not in {"100644", "100755"}:
        raise ValueError("Source distribution requires a tracked regular DISCLAIMER file")
    disclaimer = root / "DISCLAIMER"
    if disclaimer.is_symlink() or not disclaimer.is_file() or not disclaimer.read_text(encoding="utf-8").strip():
        raise ValueError("Source distribution requires a nonempty regular DISCLAIMER file")
    archived_links = {name.casefold() for name, mode in tracked.items() if mode == "120000"}
    records = []
    for name in sorted(names):
        info = tarfile.TarInfo(f"{prefix}/{name}")
        info.mtime = epoch
        info.mode = 0o644
        data = generated.get(name)
        if name in tracked:
            path = root / name
            if not path.parent.resolve().is_relative_to(root):
                raise ValueError(f"Tracked path escapes working tree through a symlink: {name}")
            mode = tracked[name]
            if mode == "120000":
                # Git on Windows may store links as plain target-text placeholders.
                target = os.readlink(path) if path.is_symlink() else os.fsdecode(path.read_bytes())
                target = validate_link(name, target, archived_links)
                info.type = tarfile.SYMTYPE
                info.mode = 0o777
                info.linkname = target
                data = b""
            else:
                if path.is_symlink() or not path.is_file():
                    raise ValueError(f"Expected regular working-tree file for Git mode {mode}: {name}")
                info.mode = 0o755 if mode == "100755" else 0o644
                data = path.read_bytes()
        assert data is not None
        info.size = len(data)
        records.append((info, data))
    output.parent.mkdir(parents=True, exist_ok=True)
    with output.open("wb") as destination:
        with gzip.GzipFile(filename="", mode="wb", fileobj=destination, mtime=epoch) as compressed:
            with tarfile.open(fileobj=compressed, mode="w", format=tarfile.PAX_FORMAT) as archive:
                for info, data in records:
                    archive.addfile(info, io.BytesIO(data))
    return len(records)


def validate_link(name, target, archived_links=()):
    """Require contained direct targets, conservatively rejecting symlink chaining.

    Check each component before processing any following '..': lexical cleanup
    alone can hide escapes through links to ancestor directories. The complete,
    case-folded link set also rejects cycles and case-insensitive alias traversal
    without depending on archive order or host symlink support.
    """
    if not target or "\0" in target or "\\" in target or ":" in target or target.startswith("/"):
        raise ValueError(f"Unsafe symlink target for {name}: {target!r}")
    parts = list(PurePosixPath(name).parts[:-1])
    for part in target.split("/"):
        if part == "..":
            if not parts:
                raise ValueError(f"Unsafe symlink target for {name}: {target!r}")
            parts.pop()
        elif part not in {"", "."}:
            parts.append(part)
            if "/".join(parts).casefold() in archived_links:
                raise ValueError(f"Unsafe symlink target for {name}: {target!r}; "
                                 "traverses an archived symlink")
    return target


def main(argv=None):
    """Build the archive requested by Gradle's sourceDistribution Exec task."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--licenses", required=True, type=Path, help="Generated build/licenses/source tree")
    parser.add_argument("--output", required=True, type=Path, help="Output .tar.gz archive")
    parser.add_argument("--allow-dirty", action="store_true",
                        help="Development only: allow uncommitted tracked changes (never for releases)")
    args = parser.parse_args(argv)
    try:
        epoch = int(os.environ.get("SOURCE_DATE_EPOCH", "0"))
        if not 0 <= epoch <= 0xffffffff:
            raise ValueError("SOURCE_DATE_EPOCH must be between 0 and 4294967295")
        count = create_archive(ROOT, args.licenses, args.output, epoch, allow_dirty=args.allow_dirty)
    except (OSError, ValueError, tarfile.TarError) as error:
        print(f"Source distribution failed: {error}", file=sys.stderr)
        return 1
    print(f"Source distribution created: {args.output} ({count} files)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
