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

"""Integration-test the real Gradle license pipeline with isolated Maven fixtures.

Run after building the tools, sourceDistribution, and the nullaway, jmh and
annotations thin/source/Javadoc JARs and projectLicenseDir tasks. Fixtures and
logs live under build/license-check; no repository dependency declaration, source
file or Maven cache is rewritten.
The normal tool JAR is restored after the packaging regressions, even on failure;
the final normal tool-licensing invocation restores its generated binary tree.
Missing-source evidence is tested only in the disposable release extraction.
Every Gradle invocation has a 120-second timeout; invocations run sequentially.
The forbidden-license fixture downloads canonical GPLv3 text from a pinned SPDX
release with a 30-second timeout.
"""

from pathlib import Path
import os
import subprocess
import shutil
import tarfile
import urllib.request
import zipfile

from check_jar_licenses import check_jar

ROOT = Path(__file__).resolve().parents[1]
TASK = ":jar-infer:jar-infer-cli:binaryLicenseDir"
GROUP = "local.nullaway.licensefixture"
SHADOW_TASK = ":jar-infer:jar-infer-cli:shadowJar"
GPL_TEXT_URL = "https://raw.githubusercontent.com/spdx/license-list-data/v3.27.0/text/GPL-3.0-only.txt"


def fixture(repository, group, artifact, version, license_text=None, license_name=None, *,
            legal_entries=None, license_url="https://opensource.org/license/mit"):
    """Create an isolated Maven artifact with independently controlled metadata."""
    directory = repository / group.replace(".", "/") / artifact / version
    directory.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(directory / f"{artifact}-{version}.jar", "w") as archive:
        entry = zipfile.ZipInfo("fixture.txt", date_time=(2020, 1, 1, 0, 0, 0))
        archive.writestr(entry, b"License-generation integration fixture\n")
        if license_text is not None:
            entry = zipfile.ZipInfo("META-INF/LICENSE", date_time=(2020, 1, 1, 0, 0, 0))
            archive.writestr(entry, license_text)
        for name, data in sorted((legal_entries or {}).items()):
            entry = zipfile.ZipInfo(name, date_time=(2020, 1, 1, 0, 0, 0))
            archive.writestr(entry, data)
    license_xml = (f"<licenses><license><name>{license_name}</name>"
                   f"<url>{license_url}</url></license></licenses>"
                   if license_name else "")
    (directory / f"{artifact}-{version}.pom").write_text(
        '<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>'
        f"<groupId>{group}</groupId><artifactId>{artifact}</artifactId><version>{version}</version>"
        f"{license_xml}</project>", encoding="utf-8")


def init_script(path, repository, coordinate, *, guard=False, source_marker=False, force=False):
    """Inject fixtures only into this invocation's resolved tool configuration."""
    group, artifact, _ = coordinate.split(":")
    extra_filter = f"includeModule('{group}', '{artifact}')" if guard else ""
    forced = (f"target.configurations.named('runtimeClasspath') {{ resolutionStrategy.force('{coordinate}') }}"
              if force else "")
    # An existing project dependency receives a test-only source-contribution
    # marker. This verifies real project graph propagation without adding runtime
    # libraries whose own legal metadata could obscure the wiring regression.
    marker = ("gradle.rootProject.codeLicenseMaterials[':library-model:library-model-generator'] = ['nima']"
              if source_marker else "")
    path.write_text(f"""gradle.projectsEvaluated {{
    def target = gradle.rootProject.findProject(':jar-infer:jar-infer-cli')
    if (target != null) {{
        {marker}
        target.repositories {{
            exclusiveContent {{
                forRepository {{ maven {{ url = uri('{repository.as_uri()}') }} }}
                filter {{ includeGroup('{GROUP}'); {extra_filter} }}
            }}
        }}
        target.dependencies.add('runtimeOnly', '{coordinate}')
        {forced}
    }}
}}
""", encoding="utf-8")


def run_gradle(log, init=None, expected_error=None, *, root=ROOT, task=TASK, extra_args=()):
    """Require the real task's expected result and retain full diagnostic logs."""
    command = (["cmd.exe", "/d", "/c", "gradlew.bat"] if os.name == "nt" else ["./gradlew"])
    command += [task, "--console=plain", *extra_args]
    if init is not None:
        command += ["--init-script", str(init)]
    print(f"Checking Gradle licensing: {log.stem}", flush=True)
    result = subprocess.run(command, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, encoding="utf-8", errors="replace", timeout=120)
    log.write_text(result.stdout, encoding="utf-8")
    if expected_error is not None:
        expected = (expected_error,) if isinstance(expected_error, str) else expected_error
        if result.returncode == 0 or any(message not in result.stdout for message in expected):
            raise AssertionError(f"Expected failure {expected_error!r}; inspect {log}\n{result.stdout[-5000:]}")
    elif result.returncode:
        raise AssertionError(f"Gradle license integration failed; inspect {log}\n{result.stdout[-5000:]}")


def check_configuration_regressions(directory, repository, text):
    """Keep task listing lazy, reject exception drift, and exercise cache opt-outs."""
    init = directory / "missing-runtime.gradle"
    init_script(init, repository, f"{GROUP}:missing-runtime:1")
    run_gradle(directory / "missing-runtime-tasks.log", init, task="tasks", extra_args=("--all",))
    for group, artifact, version, reviewed in (
            ("org.ow2.asm", "asm", "9.11.2", "9.11.1"),
            ("com.google.code.findbugs", "jsr305", "3.0.3", "3.0.2")):
        # Valid permissive metadata ensures the explicit version-review guard,
        # not missing repository metadata or a license classifier, rejects it.
        fixture(repository, group, artifact, version, text, "MIT License")
        coordinate = f"{group}:{artifact}:{version}"
        init = directory / f"{artifact}-version-drift.gradle"
        init_script(init, repository, coordinate, guard=True, force=True)
        run_gradle(directory / f"{artifact}-version-drift.log", init, expected_error=(
            f"Unreviewed license exception version {coordinate}", f"{group}:{artifact}:{reviewed}",
            "config/license-distributions.gradle", "licenses/exceptions/"))
    # Success is the contract, not cache reuse: the upstream license tasks retain
    # Gradle model objects and explicitly opt out rather than breaking the build.
    run_gradle(directory / "configuration-cache.log", extra_args=(
        "--configuration-cache", "--configuration-cache-problems=fail", "--rerun-tasks"))


def check_packaging_regressions(directory, repository, text):
    """Reject forbidden known terms and unretained legal bytes, restoring the tool JAR."""
    # Use real GPLv3 terms, not MIT bytes mislabeled by the fixture POM. This is
    # a pinned SPDX release and a bounded download, used only by integration.
    with urllib.request.urlopen(GPL_TEXT_URL, timeout=30) as response:
        gpl = response.read()
    fixture(repository, GROUP, "forbidden-gpl", "1", gpl, "GPL-3.0-only",
            license_url="https://www.gnu.org/licenses/gpl-3.0.html")
    try:
        init = directory / "forbidden-gpl.gradle"
        coordinate = f"{GROUP}:forbidden-gpl:1"
        init_script(init, repository, coordinate)
        run_gradle(directory / "forbidden-gpl.log", init, expected_error=(
            "Dependencies of license category", "are not allowed for BINARY artifacts",
            "GPL-3.0-only", coordinate))
        entry = "META-INF/licenses/bundled-MIT.txt"
        fixture(repository, GROUP, "unretained-legal", "1", text, "MIT License", legal_entries={
            entry: b"Copyright 2027 Bundled fixture authors\n\n" + text})
        init = directory / "unretained-legal.gradle"
        coordinate = f"{GROUP}:unretained-legal:1"
        init_script(init, repository, coordinate)
        run_gradle(directory / "unretained-legal.log", init, task=SHADOW_TASK,
                   expected_error=("Unretained legal resource", coordinate, entry))
    finally:
        # Even if a guard regresses and creates an injected JAR, do not leave it
        # as the apparent release artifact after the regression reports failure.
        run_gradle(directory / "restore-shadow.log", task=SHADOW_TASK)


def check_source_evidence(extracted, log):
    """Remove evidence only in the disposable release extraction, then restore it."""
    if extracted.resolve() == ROOT.resolve():
        raise ValueError("Source-evidence regression requires an isolated extracted source tree")
    relative = "nullaway/src/main/java/com/uber/nullaway/fixserialization/scanners/OriginScanner.java"
    scanner = extracted / relative
    original = scanner.read_bytes()
    scanner.unlink()
    try:
        run_gradle(log, root=extracted, task="sourceLicenseDir", extra_args=("--rerun-tasks",),
                   expected_error=("Stale incorporated-source license nima", relative,
                                   "config/license-distributions.gradle"))
    finally:
        scanner.write_bytes(original)


# Deliberately independent of sourceLicenseMaterials/codeLicenseMaterials: deriving
# these expectations from Gradle would let omissions in those maps pass unnoticed.
EXPECTED_MATERIALS = {
    "errorProne": ("local.nullaway.source:error-prone-derived:2014", "error-prone-derived/NOTICE"),
    "nima": ("local.nullaway.source:nima-scanners:2025", "nima-scanners/LICENSE"),
    "pig": ("org.apache.pig.source:pig-helper:59ec4a3", "pig-helper/NOTICE"),
    "jabref": ("local.nullaway.source:jabref-examples:2026", "jabref-examples/LICENSE"),
    "brandon": ("local.nullaway.source:brandon-mintern:2017", "brandon-mintern/LICENSE"),
}
MODULE_MATERIALS = {"nullaway": {"errorProne", "nima"}, "jmh": {"pig"}, "annotations": set()}


def check_materials(resources, expected, scope, *, root=ROOT):
    """Assert independently expected coordinates and retained original legal text."""
    for name in ("LICENSE.txt", "NOTICE"):
        if name not in resources:
            raise AssertionError(f"{scope}: missing {name}; build its license task and JARs first")
    license_text = resources["LICENSE.txt"].decode("utf-8-sig").replace("\r\n", "\n")
    combined = "\n".join(data.decode("utf-8-sig").replace("\r\n", "\n")
                         for data in resources.values())
    for key, (coordinate, legal_input) in EXPECTED_MATERIALS.items():
        if key in expected:
            if coordinate not in license_text:
                raise AssertionError(f"{scope}: missing source material {coordinate}")
            original = (root / "licenses/source" / legal_input).read_text(encoding="utf-8-sig").strip()
            if not original or original not in combined:
                raise AssertionError(f"{scope}: missing original terms/notice for {coordinate}")
        elif coordinate in combined:
            raise AssertionError(f"{scope}: unrelated source material {coordinate}")
    if not expected:
        base = root / "LICENSE-project.txt"
        if not base.is_file():
            base = root / "LICENSE.txt"
        if license_text.strip() != base.read_text(encoding="utf-8-sig").strip():
            raise AssertionError(f"{scope}: annotations must carry only the project license")
        if any(name.startswith("licenses/") for name in resources):
            raise AssertionError(f"{scope}: annotations must not carry third-party legal files")


def check_module_materials(root=ROOT):
    """Check both generated module trees and built thin/source/Javadoc artifacts."""
    for module, expected in MODULE_MATERIALS.items():
        directory = root / module / "build/licenses/project"
        resources = {path.relative_to(directory).as_posix(): path.read_bytes()
                     for path in directory.rglob("*") if path.is_file()}
        check_materials(resources, expected, str(directory), root=root)
        jars = sorted(path for path in (root / module / "build/libs").glob("*.jar")
                      if not path.name.endswith("-jmh.jar"))
        if not jars:
            raise AssertionError(f"Build {module}'s JARs before running license integration checks")
        for jar in jars:
            if jar.stem.endswith("-javadoc"):
                # The independently checked base tree must match exactly, with
                # only the suffix derived from this JAR's doclet legal/ files.
                errors = check_jar(root, jar)
                if errors:
                    raise AssertionError(f"{jar}: " + "; ".join(errors))
                continue
            with zipfile.ZipFile(jar) as archive:
                resources = {name[len("META-INF/"):]: archive.read(name)
                             for name in archive.namelist()
                             if name in {"META-INF/LICENSE.txt", "META-INF/NOTICE"}
                             or (name.startswith("META-INF/licenses/") and not name.endswith("/"))}
            check_materials(resources, expected, str(jar), root=root)


def extract_source(source, sandbox):
    """Extract regular files beneath the archive's required single top-level prefix."""
    prefix = source.name.removesuffix(".tar.gz")
    if not (source.name.endswith("-incubating-src.tar.gz") and prefix.startswith("apache-nullaway-")):
        raise AssertionError(f"Not an incubating source distribution: {source}")
    with tarfile.open(source, "r:gz") as archive:
        members = archive.getmembers()
        if not members or any(
                not member.name.startswith(prefix + "/")
                or any(part in {"", ".", ".."} for part in member.name.split("/"))
                for member in members):
            raise AssertionError(f"Source archive must contain only members under {prefix}/")
        archive.extractall(sandbox, members=[member for member in members if member.isfile()], filter="data")
    extracted = sandbox / prefix
    if not (extracted / "DISCLAIMER").read_text(encoding="utf-8").strip():
        raise AssertionError("Source distribution has no incubation disclaimer")
    return extracted


def main():
    """Check selection changes, unknown metadata, and exact-version override guards."""
    directory = ROOT / "build/license-check/generation-regression"
    repository = directory / "repository"
    repository.mkdir(parents=True, exist_ok=True)
    text = (ROOT / "licenses/source/nima-scanners/LICENSE").read_bytes().replace(
        b"Nima Karimipour", b"License integration fixture authors")
    fixture(repository, GROUP, "sample", "1", text, "MIT License")
    fixture(repository, GROUP, "sample", "2", text, "MIT License")
    fixture(repository, GROUP, "unlicensed", "1")
    fixture(repository, GROUP, "asm", "9.11.1")
    fixture(repository, "org.ow2.asm", "asm", "9.11.1", text, "MIT License")
    generated = ROOT / "jar-infer/jar-infer-cli/build/licenses/binary"
    try:
        check_configuration_regressions(directory, repository, text)
        check_packaging_regressions(directory, repository, text)
        for version in ("1", "2"):
            init = directory / f"version-{version}.gradle"
            init_script(init, repository, f"{GROUP}:sample:{version}", source_marker=True)
            run_gradle(directory / f"version-{version}.log", init)
            license_text = (generated / "LICENSE.txt").read_text(encoding="utf-8")
            if f"{GROUP}:sample:{version}" not in license_text:
                raise AssertionError(f"Current resolved fixture version {version} missing from generated LICENSE")
            marker = "local.nullaway.source:nima-scanners:2025"
            if marker not in license_text:
                raise AssertionError("Project source-contribution propagation is missing")
            other = "2" if version == "1" else "1"
            if f"{GROUP}:sample:{other}" in license_text:
                raise AssertionError("Generated LICENSE retained a stale dependency version")
        init = directory / "unlicensed.gradle"
        init_script(init, repository, f"{GROUP}:unlicensed:1")
        run_gradle(directory / "unlicensed.log", init, expected_error="Unable to identify license")
        init = directory / "wrong-exception-group.gradle"
        init_script(init, repository, f"{GROUP}:asm:9.11.1")
        run_gradle(directory / "wrong-exception-group.log", init, expected_error="Unable to identify license")
        init = directory / "changed-upstream-license.gradle"
        init_script(init, repository, "org.ow2.asm:asm:9.11.1", guard=True)
        run_gradle(directory / "changed-upstream-license.log", init,
                   expected_error="Expecting license BSD-3-Clause")
    finally:
        run_gradle(directory / "restore.log")
    final = (generated / "LICENSE.txt").read_text(encoding="utf-8")
    if (GROUP in final or "local.nullaway.source:nima-scanners:2025" in final
            or any(generated.rglob(f"{GROUP}/*"))):
        raise AssertionError("Generated release licensing retained fixture artifacts after dependency removal")
    # Rebuilding from the source release must not reuse its expanded source
    # LICENSE as the base for an unrelated thin binary such as annotations.
    archives = list((ROOT / "build/distributions").glob("apache-nullaway-*-incubating-src.tar.gz"))
    if not archives:
        raise AssertionError("Build sourceDistribution before running license integration checks")
    source = max(archives, key=lambda path: path.stat().st_mtime_ns)
    sandbox = directory / "source-rebuild"
    if sandbox.exists():
        shutil.rmtree(sandbox)
    sandbox.mkdir()
    extracted = extract_source(source, sandbox)
    resources = {name: (extracted / name).read_bytes() for name in ("LICENSE.txt", "NOTICE")}
    resources.update({path.relative_to(extracted).as_posix(): path.read_bytes()
                      for path in (extracted / "licenses").rglob("*") if path.is_file()})
    check_materials(resources, set(EXPECTED_MATERIALS), str(source))
    check_module_materials()
    run_gradle(directory / "source-rebuild.log", root=extracted, task=":annotations:projectLicenseDir")
    rebuilt = extracted / "annotations/build/licenses/project"
    check_materials({path.relative_to(rebuilt).as_posix(): path.read_bytes()
                     for path in rebuilt.rglob("*") if path.is_file()}, set(), str(rebuilt))
    check_source_evidence(extracted, directory / "missing-source-evidence.log")
    print("Gradle license integration checks passed: added/removed dependencies and source materials, "
          "independent source/module inclusions, identical-JAR version changes, missing metadata, "
          "exact exception coordinates/terms and version drift, lazy task listing, configuration-cache fallback, "
          "source-evidence guard, forbidden-license policy, unretained legal-resource guard, "
          "and prefixed source-release rebuild")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
