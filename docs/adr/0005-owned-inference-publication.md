# Publish inference results only after completing their owned inputs

## Status

Proposed

### Related ADRs

- [ADR-0002: Isolate generic inference at each invocation](0002-call-specific-inference.md)
- [ADR-0004: Infer annotated types from bounds instead of repairing them from arguments](0004-annotated-bound-inference.md)
- [ADR-0006: Preserve exact source proofs for inference diagnostics](0006-inference-diagnostic-provenance.md)

## Context

Nested generic calls and implicitly typed lambdas can be analyzed while an enclosing inference
problem is still choosing type arguments. A type available during that analysis can contain a
fresh variable belonging to the enclosing solver. It is not necessarily a reusable answer.

The [author's explanation of the result contract](https://github.com/apache/nullaway/pull/2084#issuecomment-6568561231)
distinguishes complete substitutions from candidates useful only for diagnostics, and identifies
dependence on outer inference as a separate concern. The
[lambda-inference design](https://github.com/apache/nullaway/pull/1930) uses scoped implicit-parameter
types, because javac's attributed lambda parameter types can lose nested nullness.

ADR-0002 owns site identity; ADR-0004 owns bound solving. This record concerns what consumers can
use after a solve, not how candidates are constructed. ADR-0006 owns failure provenance and reporting.

### Goals

- **G1.** Prevent provisional information from one inference context from becoming another context's answer.
- **G2.** Preserve usable information without treating a partially known type as a fully inferred substitution.
- **G3.** Make result eligibility explicit rather than dependent on a consumer remembering how inference ran.

## Decision

We will distinguish diagnostic candidates, usable substitutions, and unresolved dependencies on
an enclosing inference problem. Before publishing a call type or functional target as usable,
we will complete its owned variables and establish that it does not depend on unresolved foreign inputs.

### Terms

- **Owned variable**: a fresh inference variable registered by the current solver.
- **Foreign input**: an unresolved fresh variable owned by an enclosing solver, wherever it occurs
  in an input type or its bounds. An ordinary fixed caller type parameter is not a foreign input.
- **Incomplete candidate**: a candidate for which inference has not established a full annotated
  substitution, including a candidate lacking its javac instantiation.
- **Inconsistent candidate**: a candidate for which inference has established conflicting constraints.
  A candidate can be both incomplete and inconsistent.
- **Publication**: making an inference artifact available outside its temporary inference environment,
  including retaining it for a later lookup. An artifact may be explicitly diagnostic-only.
- **Usable artifact**: a call signature/result or functional-interface target offered to consumers
  as a completed type, rather than as diagnostic evidence.

### Rules

- **R1** (generic inference). Solver results distinguish incompleteness from inconsistency, separately
  from unresolved foreign-input dependencies. A candidate's presence in a result does not certify it
  as a full substitution.
- **R2** (call typing). Publish a usable artifact only after substituting its resolved owned variables
  throughout the artifact, with no remaining solver-private fresh symbols or unresolved foreign inputs.
  Every inferred substitution used to certify that artifact is complete and consistent.
- **R3** (call typing). Evaluate a functional argument's target independently of the enclosing call's
  result: an incomplete call does not by itself prevent publication of a completed, consistent target
  whose inputs contain no unresolved foreign dependency. This does not require caching the target.
- **R4** (lambda inference). Implicit lambda-parameter types are scoped to the inference environment
  that supplies them. Nested analysis restores the previous environment on exit, including failure,
  rather than leaving provisional types installed for later analysis.
- **R5** (inference reuse). Reuse does not treat a diagnostic-only candidate as a certified substitution
  or expose an artifact dependent on unresolved foreign inputs as an independent answer. Whether
  independent nested results are eligible for caching, or only outermost results are, remains O1.
- **R6** (generic inference, call typing). A published result is a snapshot: later constraint generation
  or restoration of temporary lambda state does not mutate previously published candidates, statuses,
  or dependency information.

### Confirmation

These references identify inspected definitions, not passing test runs. Definitions were inspected
at `cebf82df` ([the structured-solving proposal](https://github.com/apache/nullaway/pull/2086)) and
`f7f01eae` ([the executable-integration proposal](https://github.com/apache/nullaway/pull/2098)).
Paths name the relevant test sources without assuming those definitions exist on the documentation base.

- **R1**: `TypedSolutionTests.incompleteCandidateIsNotInconsistentAndDoesNotPoisonOtherSites`,
  `inconsistentCandidateNeedNotBeIncomplete`, and
  `unknownEvidenceAndConcreteConflictCanCoexistForOneCandidate`, in
  `nullaway/src/test/java/com/uber/nullaway/generics/TypedSolutionTests.java`.
- **R2**: `GenericMethodLambdaOrMethodRefArgTests.ownedNestedLambdaSymbolsAreCompletedBeforePublication`
  in `nullaway/src/test/java/com/uber/nullaway/jspecify/GenericMethodLambdaOrMethodRefArgTests.java`.
- **R3**: inspect the separately certified functional-target path in
  `nullaway/src/main/java/com/uber/nullaway/generics/GenericsChecks.java` against the publication
  contract in the executable-integration proposal. The source-level
  `GenericMethodLambdaOrMethodRefArgTests.unrelatedSiblingInferenceRemainsIndependent` provides
  an independence control, not an exhaustive test of target publication.
- **R4**: inspect scoped lambda-input installation and restoration in that implementation,
  including exceptional exits. The lambda-inference design describes the environment being restored.
- **R5**: inspect reuse eligibility and all consumers of candidate versus certified-substitution
  views. This confirms the separation, not either unresolved caching choice in O1.
- **R6**: inspect result construction for immutable copies of candidates, status sets, and dependencies.

### Alternatives considered

- **A1. Return only a map of inferred types.** The result-contract explanation identifies information
  a map alone does not convey: incompleteness, contradictions, and foreign dependencies (G2, G3, R1).
  This is an objection to an unqualified map as the completed solver contract, not to a simpler
  foundation that does not yet offer the richer semantics.
- **A2. Treat every symbolic lambda input as permanently foreign.** A symbolic variable owned by
  the current problem can be completed before publication. Conflating it with unresolved enclosing
  inference withholds an answer even after its dependency has been resolved (G2, R2).
- **A3. Cache only outermost solves.** This remains a candidate in O1, not a rejected design.

## Consequences

Negative:

- R1 and R2 require consumers to distinguish several forms of result instead of accepting any type
  present in a map. The extra status is information needed to avoid publishing a provisional answer.
- R5 can require recomputation when an earlier answer depended on an inference context that is no
  longer active. No numerical performance budget or benefit from broader caching is implied.

## Open points

- **O1. Reuse policy.** The solver author and maintainers must choose between dependency-proven
  reuse of independent nested results and caching only outermost solves. The
  [outermost-only proposal](https://github.com/apache/nullaway/pull/2086#discussion_r4575416803)
  reports the same solve count with less tracking at revision `d0f59283`; that experiment was not
  rerun for this record. This determines the eligibility boundary in R5, not permission to publish
  incomplete or foreign-dependent artifacts under R2. The storage of partial diagnostic results
  separately or alongside other cache entries is also undecided; R1 requires a distinction in meaning,
  not separate maps.
