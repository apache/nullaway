# Infer annotated types from bounds instead of repairing them from arguments

## Status

Proposed

### Related ADRs

- [ADR-0001: Show where generic types disagree on nullability](0001-generic-nullability-diagnostics.md)
- [ADR-0002: Isolate generic inference at each invocation](0002-call-specific-inference.md)
- [ADR-0003: Share executable resolution without mixing modeled and unmodeled types](0003-shared-executable-resolution.md)
- [ADR-0005: Publish inference results only after completing their owned inputs](0005-owned-inference-publication.md)
- [ADR-0006: Preserve exact source proofs for inference diagnostics](0006-inference-diagnostic-provenance.md)
- [ADR-0007: Carry enhanced array components into ordinary dataflow](0007-enhanced-array-dataflow.md)

## Context

A top-level nullness answer cannot distinguish `Box<String>` from
`Box<@Nullable String>`. Both boxes are non-null; their contents differ.
[#1585](https://github.com/apache/nullaway/issues/1585) explains why javac's inferred
types alone do not retain the information NullAway needs. Its flatMap example
requires an entire `Box<@Nullable String>` as the replacement for a type variable.

Preserving a type and propagating constraints through it are different tasks.
For example, these bounds on two inference variables imply a nullable element
argument for the outer call:

```text
List<@Nullable String> <: alpha
alpha <: List<beta>
```

The [maintainer's investigation](https://github.com/apache/nullaway/pull/2084#issuecomment-6546176654)
reports that full substitutions alone handled the flatMap case, but disabling
structured incorporation broke nested identity calls and dependent bounds.
Those are reported experiments, not measurements repeated for this record.

ADR-0002 owns inference-site identity; ADR-0003 owns call preparation. Candidate
statuses, publication, and external dependencies belong to ADR-0005; source proofs
and reporting belong to ADR-0006. ADR-0001 owns diagnostic presentation.
ADR-0007 owns consumption of inferred array components by dataflow, rather than
array types participating in inference itself.

### Goals

- **G1.** Preserve nested nullness without relying on where javac happens to retain annotations.
- **G2.** Let interdependent calls and declaration bounds contribute to inference.
- **G3.** Replace special-case argument repairs with one source of inferred types.

## Decision

We will derive full annotated type arguments from bounds, propagate their
structured consequences, and replace argument-based repair with solver answers.
How a declared-bound violation crosses the solver boundary, including what remains
available for unrelated variables after that violation, is left open in O1.

### Terms

- **Bound**: a lower, upper, or declaration-bound requirement on an inference variable.
- **Structured incorporation**: deriving additional constraints from relationships
  between bounds, including constraints at nested type positions.
- **Argument-based repair**: inferring missing nested annotations by copying them
  from actual arguments back onto an attributed call type outside the solver.
  Applying a solver substitution or restoring explicit declaration annotations is
  not argument-based repair.

### Rules

- **R1** (generic inference). The solver's inferred type arguments describe nested
  nullness as well as top-level nullness, using constraints from annotated inputs
  and applicable library models rather than only a qualifier per variable.
- **R2** (generic inference). Javac supplies the Java type structure for inferred
  instantiations; annotations on those attributed instantiations are not, by
  themselves, evidence for nullness constraints. NullAway does not choose overloads
  or invent a replacement Java inference result.
- **R3** (generic inference). Before choosing substitutions, inference propagates
  consequences between structured bounds and declaration dependencies, including
  dependencies exposed by earlier consequences, rather than resolving each
  variable solely from its initially recorded bounds.
- **R4** (generic inference). Candidate checking validates lower, upper, and declared
  bounds independently of how the candidate was constructed; failure to merge or
  unfold a candidate does not count as successful validation. The outcome passed
  to consumers after a declared-bound violation, including retention of unrelated
  candidates, is outside this rule's settled scope pending O1.
- **R5** (call typing). Call typing uses the solver's annotated answers rather than
  argument-based repair as a second inference mechanism.

### Confirmation

These references identify test definitions and their intended checks, not passing
runs. Definitions were checked at published revisions `5b7e2531` ([#2084](https://github.com/apache/nullaway/pull/2084))
and `cebf82df` ([#2086](https://github.com/apache/nullaway/pull/2086)).

- **R1, R2**: `GenericMethodTests.issue1585NestedNullnessInSubstitution` and
  `fullTypeSubstitutionPreservesOccurrenceOverrides`, in
  `nullaway/src/test/java/com/uber/nullaway/jspecify/GenericMethodTests.java`;
  [the motivating example](https://github.com/apache/nullaway/issues/1585#issuecomment-6006334300).
- **R3**: `StructuredInferenceTests.structuredBoundsConstrainNestedCallsAndDependentVariables`,
  in `nullaway/src/test/java/com/uber/nullaway/jspecify/StructuredInferenceTests.java`;
  [the incorporation investigation](https://github.com/apache/nullaway/pull/2084#issuecomment-6546176654).
- **R4**: `StructuredInferenceTests.inheritedAndCyclicDeclarationBoundsAreCheckedIndependently`
  in that file, and `StructuredBoundsTests.validationChecksEachBoundIndependentlyOfCandidateConstruction`
  in `nullaway/src/test/java/com/uber/nullaway/generics/StructuredBoundsTests.java`;
  [the validation review](https://github.com/apache/nullaway/pull/2086#discussion_r4575117779).
  These cases do not settle O1 or establish coverage of every bound-checking path.
- **R5**: inspect call typing for the absence of argument-based repair. The
  [repair-removal experiment](https://github.com/apache/nullaway/pull/2084#issuecomment-6830626073)
  names `GenericMethodTests.issue1455` and
  `GenericDiamondTests.genericMethodTypeVarParamWithDiamondArg` as controls for
  behavior supplied by the repair; neither test alone proves its removal.

### Alternatives considered

- **A1. Infer only top-level nullness and trust javac for nested annotations.** The
  flatMap example loses the distinction that G1 requires (R1).
- **A2. Add another argument-based repair for each annotation-loss case.** The
  maintainer [preferred the deeper inference fix](https://github.com/apache/nullaway/issues/1942#issuecomment-6075219381)
  over another narrow hack. Replacing repairs is also an explicit goal of
  [#1932](https://github.com/apache/nullaway/issues/1932) (G3, R5).
- **A3. Preserve full types without structured incorporation.** That addresses
  preservation, but not the nested-call and dependent-bound cases isolated by the
  investigation. It is not the complete answer to G2 (R3).

## Consequences

Structured solving and independent validation add work beyond top-level inference.
The maintainer [accepted some performance overhead](https://github.com/apache/nullaway/pull/2086#issuecomment-7862582713)
without choosing a numerical budget or accepting repeated input-dependent work.

## Open points

- **O1. Declared-bound failures.** The solver author and maintainers must choose
  between returning violations as data while retaining unrelated candidates, as
  proposed in [F95](https://github.com/apache/nullaway/pull/2086#discussion_r5033835138),
  and exception/fallback handling at the solver boundary. F95 documents lost
  candidates and repeated attribution work in the latter design; it is a proposal,
  not an accepted replacement. R4 does not decide the failure-result contract.
  Resolution needs an explicit contract for retained candidates and violations,
  coordinated with ADR-0005 and ADR-0006, before this record can be accepted.
