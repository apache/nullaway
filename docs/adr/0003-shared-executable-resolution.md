# Share executable resolution without mixing modeled and unmodeled types

## Status

Proposed

### Related ADRs

- [ADR-0002: Isolate generic inference at each invocation](0002-call-specific-inference.md)
- [ADR-0005: Publish inference results only after completing their owned inputs](0005-owned-inference-publication.md)

## Context

Generic inference and argument checking both need the type of the method or
constructor being called. Receiver type arguments, enclosing instances, explicit
type arguments, and library models affect that type at different stages.
ADR-0002 defines the inference-site identity used by this preparation.

Separate preparation paths have disagreed about constructor result annotations
and anonymous-class constructor symbols. The
[constructor review](https://github.com/subhramit/NullAway/pull/5#pullrequestreview-5482813975)
proposed one shared description of a call instead of syntax-specific decisions
spread across its consumers.

A shared description is not enough if its executable type has different meanings
for different callers. The
[modeled/unmodeled review finding](https://github.com/apache/nullaway/pull/2085#discussion_r4992056371)
shows how that ambiguity can apply models twice or hand a caller a type whose
quantified variables have already been removed.

ADR-0005 owns when inferred results can be retained or reused. Shared resolution
here describes the inputs to inference and checking, not a new caching policy.

### Goals

- **G1.** Give inference and checking consistent declaration and receiver information.
- **G2.** Make it clear whether a type already includes handler-provided models.
- **G3.** Avoid resolving the same receiver-dependent member type again within one
  preparation request.

## Decision

We will prepare method and constructor calls through shared executable resolution.
The receiver-substituted, unmodeled executable type will remain distinct from the
modeled method type used for inference.

### Terms

- **Declaration**: the declared method or constructor whose contract is being used,
  rather than a synthetic constructor generated for an anonymous class.
- **Unmodeled executable type**: the declaration's type as a member of the relevant
  receiver or constructed type, before handler models or the call's own inferred
  type arguments are applied.
- **Modeled inference type**: the method type after applying the handler models
  used to generate inference constraints.

### Rules

- **R1** (call preparation). Inference and argument checking use one resolution
  policy for a call's declaration, receiver, and constructed type. Different
  substitutions reflect which type arguments the context fixes, not independent
  choices of declaration or enclosing instance in each consumer.
- **R2** (call preparation). Declaration-keyed models use the declared callee.
  For an anonymous-class construction, this is the superclass constructor rather
  than the synthetic anonymous-class constructor.
- **R3** (call preparation). Shared preparation keeps the unmodeled executable type
  available separately from the modeled inference type, so a consumer can tell
  whether handler models have already been applied.
- **R4** (call preparation). Within one preparation request, consumers reuse an
  already resolved receiver-dependent member type rather than resolving that
  same declaration in that same receiver again.

### Confirmation

These are source-verified test references, not claims of test execution.
Definitions were checked at published revision `d7d474cb` of
[PR #2085](https://github.com/apache/nullaway/pull/2085).

- **R1, R2**: `ConstructorDeclarationModelTests.nonGenericConstructorModelsUseDeclaration`
  and `genericConstructorParameterModelsUseDeclaration`, in
  `nullaway/src/test/java/com/uber/nullaway/generics/ConstructorDeclarationModelTests.java`.
  The [declaration-symbol review](https://github.com/apache/nullaway/pull/2085#discussion_r4575008916)
  explains the anonymous-constructor case.
- **R2, R3**: `ConstructorDeclarationModelTests.genericMethodModelsUseOwnSymbolAndInvocation`
  exercises models for explicit and inferred method type arguments in the same
  test file. Structural review of
  [`GenericsChecks.java`](../../nullaway/src/main/java/com/uber/nullaway/generics/GenericsChecks.java)
  distinguishes the unmodeled and modeled types; the test alone does not establish
  the whole separation required by R3.
- **R4**: `GenericParameterNullnessPerformanceTests.classTypeVariableFallbackReusesResolvedMemberType`,
  in `nullaway/src/test/java/com/uber/nullaway/generics/GenericParameterNullnessPerformanceTests.java`,
  counts member-type resolutions. The
  [repeated-resolution finding](https://github.com/apache/nullaway/pull/2085#discussion_r4992057479)
  identifies the work this test distinguishes.

### Justification

A shared policy makes declaration selection and receiver substitution decisions
visible together (G1, R1). Keeping modeled and unmodeled types distinct avoids
requiring every consumer to remember how a shared value was constructed (G2, R3).
Neither choice requires a cache across inference attempts.

### Alternatives considered

- **A1. Keep separate inference and checking preparation.** The constructor review
  found disagreements in result annotations and enclosing types, including a
  reported dependence on an anonymous construction elsewhere in the source.
  Shared preparation addresses that source of disagreement (R1).
- **A2. Let one executable-type value mean either modeled or unmodeled.** The
  modeled/unmodeled review identified incompatible caller expectations. A comment
  describing the two meanings would leave each consumer to distinguish them (R3).

## Consequences

Shared preparation needs to describe both the declaration contract and the
context in which a member is called. This is more explicit than asking javac for
one attributed type, but it keeps library-model lookup independent of synthetic
constructor details (R2).
