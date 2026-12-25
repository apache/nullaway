# Preserve exact source proofs for inference diagnostics

## Status

Proposed

### Related ADRs

- [ADR-0001: Show where generic types disagree on nullability](0001-generic-nullability-diagnostics.md)
- [ADR-0005: Publish inference results only after completing their owned inputs](0005-owned-inference-publication.md)

## Context

A propagated constraint can depend on several source expressions, or have several independent
explanations. A list of expressions alone cannot distinguish those cases. The
[provenance proposal](https://github.com/apache/nullaway/pull/2099) connects source proofs to
owning-site diagnostics, suppressions, and recovery of independent checks.

This record concerns evidence for inference failures, not mismatch formatting or publication
eligibility. ADR-0001 owns the formatter decision; ADR-0005 owns inference publication.
The [inference-failure discussion](https://github.com/apache/nullaway/issues/2132) distinguishes
redundant diagnostics from independent errors that happen to share a source line.

### Goals

- **G1.** Identify the source of a contradiction without exposing synthetic inference machinery.
- **G2.** Avoid cascades without hiding independent errors, including errors in sibling calls.
- **G3.** Keep alternative derivations practical without discarding premises needed for accuracy.

## Decision

We will carry exact, factored source proofs with inference constraints and use available proofs to
attribute failures and distinguish subsumed checks from independent checks.

### Terms

- **Origin**: a source expression, the call or lambda receiving its constraint, and its type when
  the constraint was recorded, including any refinement then present.
- **Support**: the Boolean combinations of origins sufficient to establish a constraint or fact.
- **Available origin**: an origin whose expression result remains usable in the diagnostic outcome
  being examined; a failed nested result can be unavailable independently of its receiving call.
- **Subsumed check**: a compatibility check whose reported mismatch follows solely from the
  already diagnosed inference conflict, with no independent declaration or occurrence contract.

### Rules

- **R1** (constraint solver). Preserve each origin's expression, receiving owner, and recorded type
  through substitution, projection, bound deduplication, and propagation, including PolyNull-derived
  relations. Propagation does not transfer ownership to an intermediate inference variable.
- **R2** (constraint solver). Preserve support exactly: AND requires every conjunct; OR permits any
  sufficient alternative. An empty conjunction needs no origin; an empty disjunction proves nothing.
  A diagnostic context containing origins is not itself a substitute for support.
- **R3** (constraint solver). Keep independent support alternatives factored rather than enumerating
  their Cartesian product. Equivalent combinations compare equal independently of construction
  order, so cyclic propagation does not invent distinct proofs merely by rediscovering a fact.
- **R4** (generic checks). Report a proof-supported conflict only when each required fact has an
  entire sufficient derivation of available origins. An unavailable origin in one alternative does
  not invalidate another complete alternative; origins from incomplete alternatives cannot be mixed.
- **R5** (generic checks). Attribute an inference conflict to the source site owning the conflicting
  constraint, rather than an enclosing call merely requesting inference. A lower-bound conflict
  explanation identifies the selected source expressions and their recorded source-level types.
- **R6** (generic checks). Evaluate suppression for an inference diagnostic in the lexical context
  of its reporting site, including a suppression on a local declaration enclosing that site.
- **R7** (generic checks). Suppress a compatibility diagnostic only when its check is subsumed.
  Preserve independent sibling, parameter, result-dimension, and explicit occurrence checks after
  inference failure. The general choice of scalar-failure presentation remains open in O1.

### Confirmation

These are verified test definitions, not claims that tests passed. The definitions were inspected at
`1b54effea0bb0343fd2e55b8272f1e925c4d5b51`; the
[provenance proposal](https://github.com/apache/nullaway/pull/2099)
describes the source-proof design. Paths identify source files, not links to absent base files.

- **R1, R2, R4**: `nullaway/src/test/java/com/uber/nullaway/generics/PolyNullProjectionProvenanceTests.java`,
  `projectionAndScalarFailuresRetainRequiredPremises` exercises projection and scalar-proof cases.
- **R2, R3**: `nullaway/src/test/java/com/uber/nullaway/generics/ShapeGuidedInferenceTests.java`,
  `sourceProofEqualityIsSemanticAcrossOrdersAndFactories` checks Boolean meaning, not origin order;
  `twentyIndependentAlternativesStayFactoredAndSnapshotStable` checks factoring and old snapshots.
- **R5**: `nullaway/src/test/java/com/uber/nullaway/jspecify/GenericInferenceErrorReportingTests.java`,
  `nestedScalarFailurePointsAtTheConstrainedCall` checks the inference diagnostic's owning site;
  `distinctLowerConflictReportsSourceArgumentsOnceInEitherOrder` checks source types and multiplicity.
- **R6**: the same diagnostic test class contains
  `nestedDeclarationBoundViolationInsideLazyInferenceLocallySuppressed`.
- **R7**: the same diagnostic test class contains
  `lowerConflictDoesNotHideAnIndependentParameterMismatch`, with exact diagnostic assertions.

### Implementation notes

Adds no requirement. A solver-local reduced ordered decision DAG is the implementation documented
in `nullaway/src/main/java/com/uber/nullaway/generics/ConstraintSolver.java` in the
[provenance proposal](https://github.com/apache/nullaway/pull/2099).
It is a recommended way to satisfy R2 and R3, not a permanent choice of BDD representation.
Origin order can guide witness preference without determining Boolean identity. Diagnostic outcome
snapshots can separate availability from the set of diagnostics already emitted.

### Justification

For support `A AND (B OR C)`, availability of A alone is insufficient; availability of A and C is
sufficient even when B is unavailable (R2, R4). Flattening the origins loses that distinction.
The proof contract explains the need for semantic equality through cycles and factoring independent
choices (G3, R3). It does not establish a universal polynomial bound for proof size.

### Alternatives considered

- **A1. Use the flattened origin list as support.** It cannot distinguish joint premises from
  alternatives, so it fails R2 and can blame a result whose necessary source is unavailable (G1).
- **A2. Enumerate every supporting combination.** Independent choices multiply even when the
  logical expression is compact; R3 retains that sharing instead (G3).
- **A3. Treat every error on the same line as redundant.** The
  [diagnostic-count discussion](https://github.com/apache/nullaway/issues/2132) gives independent
  errors sharing a line. Source lines alone cannot establish subsumption (G2, R7).

## Consequences

Positive:

- R4 permits a valid alternative explanation without reviving an unusable nested result.

Negative:

- Exact support adds retained compiler-object context and proof-combination work during inference,
  rather than only when formatting an error. Factoring does not bound every proof's size (R2, R3).

## Open points

- **O1.** NullAway maintainers, led by the inference reviewers, must settle scalar-failure presentation:
  retain the inference diagnostic, retain a concrete mismatch, or combine the cause into a note,
  as [#2132](https://github.com/apache/nullaway/issues/2132) proposes. This affects R7's presentation
  boundary, not whether an independent check survives; this record chooses no universal count per call.
