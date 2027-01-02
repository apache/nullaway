
# Versioned binary license exceptions

These are narrowly scoped inputs to `GatherLicenseTask`, not an inventory of
all dependencies and not files to copy wholesale into each archive. Use an
exception only when the exact component/version occurs in the packaged graph.
Apache-2.0 is covered by the canonical project license; resources already supplied
upstream are gathered rather than duplicated here. WALA uses separate
component directories so core-only notices do not propagate to util or shrike.

| Exact dependency/version | Terms | Retained files / reason |
| --- | --- | --- |
| `org.ow2.asm:asm:9.11.1`, `org.ow2.asm:asm-tree:9.11.1` | BSD-3-Clause, with INRIA/France Telecom copyright | `asm-9.11.1/LICENSE`: the selected JARs omit the full license text; a generic BSD template would lose the actual copyright and disclaimer. |
| `org.json:json:20260814` | Detected `CC0-1.0`; effective Public Domain declaration | `json-20260814/LICENSE`: the selected JAR omits the upstream declaration. Correct the normalizer's CC0 mapping using this release's actual short text, not a CC0 license or older JSON-java terms. |
| `com.google.code.findbugs:jsr305:3.0.2` | Apache-2.0 POM declaration **and** CC-BY-2.5 attribution for four concurrency annotations | `jsr305-3.0.2/NOTICE` and `LICENSE-CC-BY-2.5`: the binary/POM does not supply the source-specific Brian Goetz attribution and full CC terms. Do not replace them with Apache-2.0 or CC-BY-4.0. |
| `com.ibm.wala:com.ibm.wala.core:1.9.0` | EPL-2.0 AND BSD-3-Clause AND LicenseRef-WALA-Regents | `wala-core-1.9.0/`: release `LICENSE`, verbatim Regents headers (`LICENSE-Regents`, `LICENSE-Regents-2`), `LICENSE-Tobias-Blaschke`, and `SOURCE-AVAILABILITY.txt`. |
| `com.ibm.wala:com.ibm.wala.util:1.9.0` | EPL-2.0 AND LicenseRef-WALA-Regents | `wala-util-1.9.0/`: release `LICENSE`, verbatim Regents headers (`LICENSE-Regents`, `LICENSE-Regents-2`), and `SOURCE-AVAILABILITY.txt`. |
| `com.ibm.wala:com.ibm.wala.shrike:1.9.0` | EPL-2.0 | `wala-shrike-1.9.0/`: release `LICENSE` and `SOURCE-AVAILABILITY.txt`; no Regents or Tobias Blaschke notice was found in this component's main Java sources. |

## Verified sources

- **ASM:** [upstream LICENSE](https://asm.ow2.io/LICENSE.txt), matching the
  retained BSD text; selected release metadata is available in the
  [ASM POM](https://repo.maven.apache.org/maven2/org/ow2/asm/asm/9.11.1/asm-9.11.1.pom)
  and [ASM Tree POM](https://repo.maven.apache.org/maven2/org/ow2/asm/asm-tree/9.11.1/asm-tree-9.11.1.pom).
- **JSON-java:** [release `20260814` LICENSE](https://github.com/stleary/JSON-java/blob/20260814/LICENSE)
  contains the retained `Public Domain.` declaration;
  [selected POM](https://repo.maven.apache.org/maven2/org/json/json/20260814/json-20260814.pom).
  The gatherer normalizes the POM's `Public Domain` label to `CC0-1.0`.
  The override expects detected `SpdxLicense.CC0_1_0` and uses effective
  `SimpleLicense("Public Domain", https://github.com/stleary/JSON-java/blob/20260814/LICENSE)`
  with the original release text. This corrects detection; it does not relicense
  JSON-java as CC0 or substitute CC0 legal text.
- **WALA:** verified the actual
  [v1.9.0 source archive](https://github.com/wala/WALA/archive/refs/tags/v1.9.0.tar.gz)
  and the exact Maven Central source JARs for
  [core](https://repo.maven.apache.org/maven2/com/ibm/wala/com.ibm.wala.core/1.9.0/com.ibm.wala.core-1.9.0-sources.jar),
  [util](https://repo.maven.apache.org/maven2/com/ibm/wala/com.ibm.wala.util/1.9.0/com.ibm.wala.util-1.9.0-sources.jar), and
  [shrike](https://repo.maven.apache.org/maven2/com/ibm/wala/com.ibm.wala.shrike/1.9.0/com.ibm.wala.shrike-1.9.0-sources.jar).
  Each local `LICENSE` reproduces the tag's root EPL-2.0 text byte-for-byte.
  Additional notices below reproduce whole upstream comment blocks verbatim,
  including original line wrapping and comment delimiters, not generic templates:
  - Core `LICENSE-Regents`: the header in 56 main Java files, for example
    [`AbstractDemandPointsTo.java`](https://github.com/wala/WALA/blob/v1.9.0/core/src/main/java/com/ibm/wala/demandpa/alg/AbstractDemandPointsTo.java).
    `LICENSE-Regents-2` preserves the differently formatted block from
    [`DemandCastChecker.java`](https://github.com/wala/WALA/blob/v1.9.0/core/src/main/java/com/ibm/wala/examples/drivers/DemandCastChecker.java).
  - Util `LICENSE-Regents`: the header in 14 main Java files, for example
    [`AbstractMultiMap.java`](https://github.com/wala/WALA/blob/v1.9.0/util/src/main/java/com/ibm/wala/util/collections/AbstractMultiMap.java).
    `LICENSE-Regents-2` preserves the block from
    [`Logs.java`](https://github.com/wala/WALA/blob/v1.9.0/util/src/main/java/com/ibm/wala/util/math/Logs.java).
  - Core `LICENSE-Tobias-Blaschke`: the BSD header in 10 main Java files,
    including [`PrimitiveAssignability.java`](https://github.com/wala/WALA/blob/v1.9.0/core/src/main/java/com/ibm/wala/core/util/PrimitiveAssignability.java)
    and files under `com/ibm/wala/core/util/ssa/`. The copyright, contributor
    non-endorsement clause and disclaimer are retained exactly as written.
  - `LicenseRef-WALA-Regents` is a local label for the Regents' 2007 Refinement
    Analysis Tools non-assertion terms, not an SPDX-listed BSD license or a
    relicense. The effective terms combine the custom Regents notice with the
    component's other terms; the expected POM license remains EPL-2.0 for all
    three coordinates.
  - Each component has its own EPL section 3.1(a) source-availability statement.
    Package that file with the applicable binary legal tree. The release EPL-2.0
    text does not erase legacy EPL-1.0 headers or these third-party notices.
    Source access, completeness for modified distributions, and release-policy
    acceptability still require review.
- **JSR-305:** [the exact 3.0.2 source JAR](https://repo.maven.apache.org/maven2/com/google/code/findbugs/jsr305/3.0.2/jsr305-3.0.2-sources.jar)
  has the retained header in `javax/annotation/concurrent/GuardedBy.java`,
  `Immutable.java`, `NotThreadSafe.java` and `ThreadSafe.java`, including
  `Copyright (c) 2005 Brian Goetz` and the `http://www.jcip.net` origin.
  The full legal text is the original copy from
  [SPDX CC-BY-2.5](https://github.com/spdx/license-list-data/blob/main/text/CC-BY-2.5.txt);
  [Creative Commons legal code](https://creativecommons.org/licenses/by/2.5/legalcode)
  is authoritative. The [POM](https://repo.maven.apache.org/maven2/com/google/code/findbugs/jsr305/3.0.2/jsr305-3.0.2.pom)
  alone is incomplete evidence of the included source terms.

## Custom-term policy classification

The strict renderer policy classifies the exact JSON-java Public Domain
declaration and WALA Regents notice as Category A. These are local build-policy
mappings for the reviewed texts, not claims that the ASF has approved these
custom terms or the release. Reassess them when the upstream terms change;
do not generalize them to unknown licenses or to WALA's separate EPL terms.

JSON-java's retained declaration is simply `Public Domain.`; the mapping does
not substitute a CC0 license or establish provenance beyond that declaration.

The Regents notice is permissive in its stated copyright coverage: subject to
including the notice and following two disclaimer paragraphs in any distribution,
Regents agrees not to assert copyright against reproduction, preparation of
derivative works, public display, public performance, distribution or
sublicensing, in source and object-code form. That portion imposes no reciprocal
licensing or source-disclosure requirement. This supports the build's permissive
classification of the exact Regents terms, rather than treating them as generic
BSD or as additional copyleft terms.

The legal mechanism is a copyright-non-assertion promise, not a conventional
license grant. The notice expressly says the promise confers no intellectual-property rights
by implication, estoppel or otherwise, including patents, and disclaims liability,
warranties and support obligations. Do not infer a patent grant or broader
permissions from the classification. WALA's EPL requirements and any other
applicable per-file terms still apply; notice retention, source availability,
provenance and release-policy review remain necessary. This assessment is not
release approval.

## Maintenance policy

Keep overrides pinned to these exact versions and validate the expected license
metadata; do not tie exception versions to a moving dependency alias. On every
upgrade, inspect the selected POM, binary legal resources and relevant sources,
verify the upstream URLs/texts, then remove the exception when upstream resources
or updated tooling supply the required information correctly. Otherwise re-review
and add a narrowly versioned replacement; do not silently extend these exceptions
to later versions.

When reporting missing upstream legal resources, incomplete metadata or verified
gathering defects, link the issue from the relevant exception. Preserve original
text bytes and record the reason and verified source for each exception.
Collection is not legal clearance: JSR-305 attribution/release-policy review and
other unresolved matters remain in [THIRD_PARTY.md](../../THIRD_PARTY.md).
