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

"""Check JARs against their complete generated legal trees, without running Gradle.

Pass explicit module/build/libs/*.jar paths, or discover immediate outputs beside
Git-tracked build.gradle files (excluding buildSrc and gradle tooling). JMH fat
JARs (jmh/build/libs/*-jmh.jar) are development-only, not release artifacts: they
are excluded from discovery and rejected when explicitly requested. The specific
JarInfer-generated test model below is excluded for the same reason. Build release
artifacts and their build/licenses/{project,binary} trees first. Javadoc LICENSE
pointers are checked independently against the legal/ files actually in the JAR.
"""

import argparse
from collections import Counter
from pathlib import Path
import subprocess
import sys
import zipfile


ROOT = Path(__file__).resolve().parents[1]
DEFAULT_SHADOW_MODULES = (
    "jar-infer/jar-infer-cli",
    "jdk-annotations/astubx-generator-cli",
)
# JarInferTest writes this model beside its input JAR; it is not a distribution.
JARINFER_TEST_MODEL = Path(
    "jar-infer/test-java-lib-jarinfer/build/libs/test-java-lib-jarinfer.astubx.jar"
)

# Independent source-contribution expectations: checking two generated outputs
# against one another must not let both omit a known inclusion. Update on source
# provenance changes, not on runtime dependency upgrades.
CODE_MATERIALS = {
    "nullaway": (
        ("local.nullaway.source:error-prone-derived:2014",
         "licenses/local.nullaway.source/error-prone-derived-2014/NOTICE"),
        ("local.nullaway.source:nima-scanners:2025",
         "licenses/local.nullaway.source/nima-scanners-2025/LICENSE"),
    ),
    "jmh": (("org.apache.pig.source:pig-helper:59ec4a3",
             "licenses/org.apache.pig.source/pig-helper-59ec4a3/NOTICE"),),
    "annotations": (),
}


def javadoc_license_suffix(paths):
    """Describe precisely the doclet legal files bundled by this JDK."""
    if not paths:
        return b""
    return ("\nJavadoc documentation assets: see the bundled legal files\n"
            "(paths relative to the archive root):\n"
            + "".join(f"- {path}\n" for path in paths)).encode("utf-8")


def check_code_materials(module, required):
    """Catch known source inclusions omitted from both the generated tree and JAR."""
    if module not in CODE_MATERIALS:
        return []
    errors = []
    license_text = required["META-INF/LICENSE.txt"].decode("utf-8-sig")
    expected = CODE_MATERIALS[module]
    for coordinate, path in expected:
        if coordinate not in license_text:
            errors.append(f"LICENSE.txt omits known source contribution {coordinate}")
        if not required.get(f"META-INF/{path}"):
            errors.append(f"missing known source contribution text META-INF/{path}")
    if module == "annotations" and any(name.startswith("META-INF/licenses/") for name in required):
        errors.append("annotations must not bundle unrelated source or dependency license texts")
    for contributions in CODE_MATERIALS.values():
        for coordinate, path in contributions:
            if (coordinate, path) not in expected and (
                    coordinate in license_text or f"META-INF/{path}" in required):
                errors.append(f"unexpected source contribution {coordinate} in {module}")
    return errors


def discover_jars(root):
    """Inspect tracked modules' immediate outputs, excluding known non-release artifacts."""
    try:
        tracked = subprocess.check_output(
            ["git", "ls-files", "-z", "--", "build.gradle", "*/build.gradle"],
            cwd=root,
            stderr=subprocess.PIPE,
        )
    except subprocess.CalledProcessError as error:
        detail = error.stderr.decode("utf-8", errors="replace").strip()
        raise ValueError(f"Cannot discover tracked Gradle modules: {detail}") from error
    jars = set()
    for name in tracked.split(b"\0"):
        if not name:
            continue
        build = Path(name.decode("utf-8"))
        if build.name != "build.gradle" or any(
                part in {"buildSrc", "gradle"} for part in build.parts):
            continue
        if build.anchor or ".." in build.parts:
            raise ValueError(f"Unsafe tracked Gradle path: {build}")
        jars.update(path for path in (root / build.parent / "build/libs").glob("*.jar")
                    if path.is_file() and path != root / JARINFER_TEST_MODEL
                    and not (build.parent == Path("jmh") and path.name.endswith("-jmh.jar")))
    return sorted(jars)


def legal_directory(root, jar):
    """Select a generated tree by module location and known output classifiers."""
    jar = jar.resolve()
    root = root.resolve()
    if jar.parent.name != "libs" or jar.parent.parent.name != "build":
        raise ValueError(f"Cannot determine module for {jar}; expected <module>/build/libs/*.jar")
    module = jar.parent.parent.parent
    try:
        relative = module.relative_to(root).as_posix()
    except ValueError as error:
        raise ValueError(f"JAR module {module} is outside repository {root}") from error
    if jar == root / JARINFER_TEST_MODEL:
        raise ValueError("JarInfer-generated test model is not covered by release licensing; "
                         "check the module's Gradle-built JARs instead")
    if relative == "jmh" and jar.name.endswith("-jmh.jar"):
        raise ValueError("benchmark is not covered by release licensing; this JMH fat JAR is "
                         "development-only, not a release artifact; check the module's thin/source JARs instead")
    kind = "project"
    if relative in DEFAULT_SHADOW_MODULES and not jar.stem.endswith(
            ("-nonshadow", "-sources", "-javadoc")):
        kind = "binary"
    elif relative == "jdk-javac-plugin" and jar.name.endswith("-all.jar"):
        kind = "binary"

    return module / "build/licenses" / kind


def tree_resources(directory):
    """Read exactly the generated legal files, requiring the two root documents."""
    if not directory.is_dir():
        raise ValueError(f"Missing generated legal tree {directory}; rebuild its license task and JAR")
    resources = {f"META-INF/{path.relative_to(directory).as_posix()}": path.read_bytes()
                 for path in sorted(directory.rglob("*")) if path.is_file()}
    for name in ("LICENSE.txt", "NOTICE"):
        if f"META-INF/{name}" not in resources:
            raise ValueError(f"Missing generated {directory / name}; rebuild its license task and JAR")
    if not resources["META-INF/LICENSE.txt"].decode("utf-8-sig").strip():
        raise ValueError(f"Empty generated LICENSE.txt in {directory}; rebuild its license task and JAR")
    return resources


def is_legal_entry(name):
    """Recognize reserved legal namespaces and stale root LICENSE/NOTICE variants."""
    parts = name.split("/")
    if len(parts) < 2 or parts[0].casefold() != "meta-inf":
        return False
    leaf = parts[1].casefold()
    return (leaf in {"licenses", "dependency-licenses"}
            or (len(parts) == 2 and (leaf.startswith(("license", "notice"))
                                    or leaf == "third_party.md")))


def check_jar(root, jar):
    """Return all missing, duplicate, stale, or mismatched legal-resource errors."""
    directory = legal_directory(root, jar)
    required = tree_resources(directory)
    module = directory.parents[2].relative_to(root.resolve()).as_posix()
    errors = check_code_materials(module, required)
    with zipfile.ZipFile(jar) as archive:
        counts = Counter(entry.filename for entry in archive.infolist() if not entry.is_dir())
        legal_paths = sorted(name for name in counts if name.startswith("legal/"))
        if jar.stem.endswith("-javadoc"):
            required["META-INF/LICENSE.txt"] += javadoc_license_suffix(legal_paths)
            for name in legal_paths:
                if counts[name] != 1:
                    errors.append(f"duplicate {name} ({counts[name]} entries); package exactly one copy")
                if not archive.read(name).strip():
                    errors.append(f"empty Javadoc legal file {name}")
        elif legal_paths:
            errors.append("unexpected Javadoc legal/ resources in a non-documentation JAR")
        for name, data in required.items():
            count = counts[name]
            if not count:
                errors.append(f"missing {name}; rebuild the JAR with generated legal resources")
            elif count != 1:
                errors.append(f"duplicate {name} ({count} entries); package exactly one copy")
            elif archive.read(name) != data:
                errors.append(f"{name}: bytes differ from expected legal resources; rebuild the JAR")
        for name in sorted(counts):
            if name not in required and is_legal_entry(name):
                errors.append(f"unexpected legal entry {name}; remove stale or foreign legal resources")
    return errors


def main(argv=None):
    """Check explicit archives or discovered outputs, reporting actionable failures."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jars", nargs="*", type=Path, help="JAR paths (default: tracked modules' build/libs/*.jar)")
    args = parser.parse_args(argv)
    try:
        jars = args.jars if args.jars else discover_jars(ROOT)
        if not jars:
            raise ValueError("No JARs found; build the intended artifacts or pass explicit JAR paths")
    except (OSError, ValueError) as error:
        print(f"JAR license check failed: {error}", file=sys.stderr)
        return 1
    failed = False
    for jar in jars:
        try:
            errors = check_jar(ROOT, jar)
        except (OSError, ValueError, zipfile.BadZipFile, RuntimeError) as error:
            errors = [f"cannot verify archive: {error}"]
        for error in errors:
            print(f"{jar}: {error}", file=sys.stderr)
            failed = True
    if failed:
        return 1
    print(f"JAR license check passed: {len(jars)} JAR(s)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
