# Carry enhanced array components into ordinary dataflow

## Status

Proposed

### Related ADRs

- [ADR-0001: Show where generic types disagree on nullability](0001-generic-nullability-diagnostics.md)
- [ADR-0004: Infer annotated types from bounds instead of repairing them from arguments](0004-annotated-bound-inference.md)
- [ADR-0005: Publish inference results only after completing their owned inputs](0005-owned-inference-publication.md)

## Context

In [#1950](https://github.com/apache/nullaway/issues/1950), inference knows a nullable type argument
but an array-element consumer loses it. Looking only for an array symbol misses a generic call's
result and can miss nullness on a component reached through another array access.
The [author's flow diagrams](https://github.com/apache/nullaway/pull/2102#issuecomment-6562346959)
connect enhanced component types to ordinary null-use checks and existing element-flow facts.

This record concerns consuming enhanced array types, not computing substitutions or publishing
inference results; ADR-0004 and ADR-0005 own those decisions. ADR-0001 owns mismatch formatting.
[JSpecify's type components](https://jspecify.dev/docs/spec/#type-components) distinguish each array
component from its containing array. The chosen flow integration is not a new nullness semantics.

### Goals

- **G1.** Make inferred component nullness useful at the same ordinary null-use checks as written types.
- **G2.** Retain useful flow refinements without treating a fact about one slot as a fact about another.
- **G3.** Recover enhanced types during transfer without recursively starting dataflow analysis.

## Decision

We will feed enhanced array component types into ordinary JSpecify-mode dataflow and null-use
checks, retaining valid element-flow facts. The slot model and the boundary of restricted recovery
queries remain explicit design questions rather than inferred acceptance of the current code.

### Terms

- **Enhanced array type**: an array expression's type with NullAway's recovered or inferred nested
  nullness, including the nullness of each array component.
- **Array slot**: an array object together with one evaluated index, not an array variable alone.
- **Tracked slot**: an array slot for which the analysis represents an element-flow fact; the extent
  of this set is unresolved in O1.
- **Restricted recovery query**: an enhanced-type query allowed to read running analysis but not to
  start an analysis; the entry points receiving this restriction are unresolved in O2.

### Rules

- **R1** (generic checks, dataflow). In JSpecify mode, obtain an array read's component nullness from
  its enhanced array type, including direct generic-call results and inferred locals. Do not require
  a symbol on the array expression to use that type.
- **R2** (generic checks, dataflow). In JSpecify mode, project one array dimension per element read.
  Supply the projected component nullness to ordinary dereference, enhanced-for variable, unboxing,
  and generic-argument checking, without collapsing array-root and component nullness.
- **R3** (dataflow). For a tracked slot in JSpecify mode, use an applicable element-flow fact instead
  of replacing it with declared component nullness, retaining its exact nullness lattice value.
  Which slots can establish and reuse a fact depends on O1; R3 does not choose a representation.
- **R4** (dataflow). Before reusing a tracked-slot fact in JSpecify mode after an assignment,
  invalidate it when the write or rebinding may change the slot or its contents. Slot coverage,
  overlap, and assignment-refinement boundaries depend on O1; R4 chooses no general call-effect policy.
- **R5** (generic checks). A restricted recovery query and its nested type queries or lambda-environment
  setup must not start dataflow analysis. Nested queries cannot relax that restriction, and query exit
  restores the previous restriction. Whether a transfer-function query is restricted depends on O2.
- **R6** (generic checks, dataflow). A restricted recovery query uses refinements from the applicable
  running analysis when available; without one it retains available type information rather than
  starting analysis. The query boundary depends on O2, not solely on a caller's chosen flag value.

### Confirmation

These are verified definitions, not passing-test claims. Definitions were inspected at
`a2af5caaa8d35cf31f3d14f3a3952ac07bfe70ed`. The source path is
`nullaway/src/test/java/com/uber/nullaway/jspecify/GenericMethodTests.java`; the
[array review](https://github.com/apache/nullaway/pull/2102#pullrequestreview-6408831091)
provides the public discussion. No relative link assumes those definitions exist on the base.

- **R1**: `inferredArrayElementDereferenceInEitherOrder` covers direct calls and inferred locals.
- **R2**: `inferredMultidimensionalArrayElementNullness`, `inferredArrayAccessAsGenericArgument`,
  `inferredArrayElementsInEnhancedFor`, and `inferredArrayElementsUnboxedInDirectEnhancedFor`.
- **R3**: `inferredArrayElementFlowRefinement` includes guards, non-null writes, and null writes.
  Its nullable-dereference assertions do not distinguish a definite-null fact from `NULLABLE`;
  exact lattice-value preservation also needs inspection of element-fact consumption in
  `nullaway/src/main/java/com/uber/nullaway/dataflow/AccessPathNullnessPropagation.java`.
- **R4**: `nullableArrayElementAliasWriteInvalidatesRefinement` and
  `nullableArrayElementIndexRebindingInvalidatesRefinement` cover particular tracked slots, not O1.
- **R5**: `inferredArrayRecoveryDoesNotStartNestedLambdaAnalysis` exercises nested-lambda recovery.
- **R6**: `inferredArrayRecoveryPreservesLambdaFlowRefinement` supplies a lambda-refinement control.
  The review's direct-versus-local counterexample is not established as covered by that control.

### Implementation notes

Adds no requirement. The author's diagrams suggest a shared component query for fast checks and
transfer. For enhanced-for lowering, the original array expression can supply the enhanced type
instead of the synthetic array temporary. An annotation fallback can serve synthetic trees.

The [path-identity review](https://github.com/apache/nullaway/pull/2102#discussion_r4976176413)
recommends resolving beneath the running analysis's own path, avoiding a compilation-unit-root
search for every read. A path cache alone does not demonstrate correct running-analysis identity.
The reviewer reports timings; they were not reproduced for this record.

### Alternatives considered

- **A1. Read component nullness only from a symbol.** The generic-result example in #1950 has no
  useful array symbol; this loses the evidence R1 is intended to expose (G1).
- **A2. Recover array types by freely starting nested analyses.** The author's recovery design uses
  a scoped no-restart restriction instead (G3, R5); its broader applicability remains O2.
- **A3. Centralize slot identity or retain a narrower representation.** Both remain candidates in
  O1. Neither blanket rejection of instance-field indices nor index-only invalidation is endorsed.

## Consequences

Positive:

- R1 and R2 connect inference precision to existing null-use diagnostics without a second array checker.

Negative:

- Enhanced-type recovery runs inside transfer and therefore interacts with analysis identity and
  reentrancy (R5, R6). The representation trade-off for refinement precision remains O1.

## Open points

- **O1.** NullAway maintainers reviewing dataflow, with @subhramit proposing and @vlsi reviewing,
  must choose between the reviewer's centralized access-path/array-slot model and a narrower existing
  representation with explicitly bounded tracking. The
  [slot-model proposal](https://github.com/apache/nullaway/pull/2102#pullrequestreview-6408831091)
  includes receiver-aware indices, path-prefix arrays, re-rooting, and shared slot queries.
  This determines R3 and R4's coverage and overlap/stability policy. The narrower option is not
  permission to conflate distinct represented slots or adopt current restrictive bugs as policy.
- **O2.** NullAway maintainers reviewing inference/dataflow must choose whether running-only policy
  applies to every transfer-function entry point carrying `calledFromDataflow`, or only to a
  documented subset such as array recovery. The
  [policy-scope question](https://github.com/apache/nullaway/pull/2102#discussion_r4976174183)
  asks how the existing flag and scoped policy relate. This determines R5 and R6's query boundary;
  neither policy unification nor an array-only exception is decided here.
