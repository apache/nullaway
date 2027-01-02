# Isolate generic inference at each invocation

## Status

Proposed

### Related ADRs

- [ADR-0005: Publish inference results only after completing their owned inputs](0005-owned-inference-publication.md)

## Context

One generic declaration can occur several times in a single inference problem.
In [#1291](https://github.com/apache/nullaway/issues/1291), the nullable argument to
one `id` call affected the result of another:

Inside a `@NullMarked` class, using JSpecify annotations:

```java
static <T extends @Nullable Object> T id(T value) { return value; }
static <A extends @Nullable Object, B extends @Nullable Object>
    A chooseFirst(A first, B second) { return first; }

void test(String nonNull, @Nullable String nullable) {
  chooseFirst(id(nonNull), id(nullable)).length(); // Expected: accepted.
  chooseFirst(id(nullable), id(nonNull)).length(); // Expected: nullable dereference.
}
```

Tracking nullness by the declaration's type parameter alone cannot distinguish
these calls. [#1932](https://github.com/apache/nullaway/issues/1932) identifies
call-specific identity as a requirement of the inference rewrite.

Declaration identity also matters after creating a fresh variable. Library models
refer to declared type parameters, not to the temporary symbols created during
inference. A separate inference problem can encounter one of those symbols as a
fixed input. ADR-0005 owns the lifetime and external-dependency questions; this
record concerns which variable and declaration that input denotes.

### Goals

- **G1.** Infer different nullness for different uses of the same generic declaration.
- **G2.** Preserve caller contracts and library models when inference crosses a
  lambda or method-reference boundary.

## Decision

We will use fresh type variables for each invocation being inferred, while
preserving their connection to the original declarations. Constraints can relate
invocations without giving them shared inference state.

### Terms

- **Inference problem**: the calls and functional expressions analyzed together
  to infer type arguments for an enclosing expression.
- **Inference site**: a particular generic method invocation, diamond constructor
  call, or reference to a generic method whose type arguments are being inferred.
- **Fixed variable**: a type variable whose instantiation is an input to the
  current inference problem, rather than a choice that problem can make.

### Rules

- **R1** (generic inference). Each inference site has distinct inference variables
  for its declared type parameters, including when several sites use the same
  declaration within one inference problem.
- **R2** (generic inference). Constraints for a method reference distinguish the
  referenced method's inferred variables from fixed caller variables in its
  functional-interface target, even when both originate from the same declaration.
- **R3** (generic inference). Bounds on fresh variables preserve relationships
  between the variables of that site without changing references to fixed variables.
- **R4** (generic inference). A fresh variable retains its declared type parameter's
  identity for library-model lookup, including when another inference problem
  encounters the fresh variable as a fixed input.

### Confirmation

The source-level tests in
[`GenericMethodTests.java`](../../nullaway/src/test/java/com/uber/nullaway/jspecify/GenericMethodTests.java)
cover R1 with `repeatedCallsToOneGenericMethodAreInferredSeparately` and
`issue1291RepeatedDiamond`, including reversed arguments and nested calls.

In
[`GenericMethodLambdaOrMethodRefArgTests.java`](../../nullaway/src/test/java/com/uber/nullaway/jspecify/GenericMethodLambdaOrMethodRefArgTests.java),
`methodRefsToOneGenericMethodInOneCallAreInferredSeparately` covers R1;
`recursiveMethodReferenceKeepsCallerTypeVariableFixed` covers R2; and
`modeledBoundPreservedForSeparateInferenceInLambdaBody` and
`modeledIntersectionBoundPreservedForSeparateInferenceInLambdaBody` cover R4,
including the intersection case that distinguishes alternative A2.
The [review of the recursive-reference case](https://github.com/apache/nullaway/pull/1965#discussion_r4300598760)
explains why a target using the same variable in every position would not
separate the correct behavior from substituting both sides.

For R3, inspect bound substitution in
[`ConstraintSolverImpl.java`](../../nullaway/src/main/java/com/uber/nullaway/generics/ConstraintSolverImpl.java).
The [author's explanation](https://github.com/apache/nullaway/pull/1965#discussion_r4302873503)
uses `V' extends Box<T'>` to show the required site-local relationship.

### Justification

Fresh variables let ordinary type traversal carry site identity. The maintainer
[preferred this approach](https://github.com/subhramit/NullAway/pull/1#pullrequestreview-5541765249)
to passing the current invocation through constraint generation and constructing
site-qualified keys throughout it (G1, R1).

### Alternatives considered

- **A1. Thread the current invocation through constraint generation.** This was
  considered workable, but the review preferred substitution with fresh variables
  as the cleaner way to express the same distinction.
- **A2. Copy modeled nullness onto fresh bounds, skipping intersections.** The
  skipped copy lost a model when a separate problem treated the fresh variable as
  fixed. The [reported lambda counterexample](https://github.com/apache/nullaway/pull/1965#discussion_r4307419588)
  motivated retaining declaration provenance instead (G2, R4). This rejects that
  incomplete encoding, not annotation restoration in general.

## Consequences

Inference state grows with the number of sites, rather than only with the number
of declared type parameters. The added distinction prevents an unrelated use of
a declaration from changing a call's result (R1).
