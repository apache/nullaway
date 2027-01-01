/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.uber.nullaway.generics;

import static com.uber.nullaway.NullabilityUtil.castToNonNull;

import com.google.common.base.Equivalence;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.VisitorState;
import com.sun.tools.javac.code.BoundKind;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.code.Types;
import com.uber.nullaway.Config;
import com.uber.nullaway.Nullness;
import com.uber.nullaway.handlers.Handler;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import javax.lang.model.type.NullType;
import javax.lang.model.type.TypeKind;
import org.jspecify.annotations.Nullable;

/**
 * Checks nested nullability of the visited LHS type against the RHS argument.
 *
 * <p>Without a recorder, the visitor caches successful wildcard containment checks. Reuse it across
 * checks while the types and their annotations remain unchanged.
 *
 * <p>A visitor with a {@link NullabilityMismatches} recorder serves one root comparison and
 * continues after a rejection, so that the diagnostic can name every rejected position. It applies
 * the same comparison rules as an ordinary visitor, and its root result agrees with the ordinary
 * check. Its {@link RecordingGraph} runs each shared comparison once; an ordinary visitor has none.
 */
public class CheckIdenticalNullabilityVisitor extends Types.DefaultTypeVisitor<Boolean, Type> {
  private final VisitorState state;
  private final GenericsChecks genericsChecks;
  private final Config config;
  private final Handler handler;
  private final ComparisonContext context;

  /**
   * What the caller of a comparison knows about the types it compares that the types do not show.
   *
   * @param uninferredTypeVariables type variables of the constructor or method whose call or method
   *     reference is being checked that can remain uninstantiated in the compared types. Where
   *     either type is one of them without an annotation, the bounds of both are ignored, and only
   *     a subtype annotated {@code @Nullable} fails.
   * @param typesAreWritten whether both types are written, as {@link WrittenTypes} defines it.
   *     Otherwise a missing annotation has unspecified nullness, and the comparison rejects only an
   *     annotation that it sees. It is asked only about a type variable without an annotation that
   *     the declared bounds reject.
   */
  record ComparisonContext(
      ImmutableSet<Symbol.TypeSymbol> uninferredTypeVariables, BooleanSupplier typesAreWritten) {
    /** A context with no uninferred type variables and two written types. */
    static final ComparisonContext WRITTEN = new ComparisonContext(ImmutableSet.of(), () -> true);
  }

  /**
   * Whether the comparison in progress rejects only an annotation that it sees, and does not judge
   * a type variable by its bounds. This holds in two places:
   *
   * <ul>
   *   <li>below a formal {@code ?}, which contains every type argument by the specification;
   *   <li>for the type arguments that an actual type has as a supertype, where unmarked code names
   *       that supertype, as {@link WrittenTypes#areSupertypeClausesWritten} decides.
   * </ul>
   */
  private boolean byAnnotation;

  /** Where to record each rejected comparison, or {@code null} to return at the first one. */
  private final @Nullable NullabilityMismatches mismatches;

  /** Successful containment checks, reusable for the lifetime of this visitor. */
  private @Nullable Set<ContainmentKey> successfulWildcardComparisons;

  /**
   * Checks in progress or finished during the current outermost wildcard comparison. Every nested
   * check must pass for the outermost check to pass, so a repeat can return true: a check still in
   * progress decides the outermost result when it finishes, and a finished one that failed has
   * already failed it. Save these results only if the outermost check succeeds; otherwise discard
   * them.
   */
  private @Nullable Set<ContainmentKey> provisionalWildcardComparisons;

  /**
   * Stops recursive bounds from rechecking the same wildcard/RHS pair, using object identity. The
   * {@link ContainmentKey}s used by {@link #successfulWildcardComparisons} and {@link
   * #provisionalWildcardComparisons} can change when capture conversion recreates other type
   * arguments, so those sets cannot replace this recursion guard.
   */
  private @Nullable IdentityHashMap<Type.WildcardType, Set<Type>> activeWildcardComparisons;

  /**
   * A class symbol, enclosing type, and all type arguments for a containment check. The ordinary
   * check keys the enclosing type and the arguments by object identity, a recording check by the
   * keys its {@link RecordingGraph} interns.
   */
  record ParameterizationKey(
      Equivalence.Wrapper<Symbol.TypeSymbol> symbol, Object enclosing, List<Object> arguments) {

    /** Keys {@code type}, using {@code keyOf} for its enclosing type and type arguments. */
    static ParameterizationKey of(Type.ClassType type, Function<@Nullable Type, Object> keyOf) {
      return new ParameterizationKey(
          Equivalence.identity().wrap(type.tsym),
          keyOf.apply(type.getEnclosingType()),
          type.getTypeArguments().stream().map(keyOf).toList());
    }
  }

  /**
   * Runs shared comparisons once where this visitor records for creating diagnostic messages;
   * {@code null} for an ordinary check.
   */
  private final @Nullable RecordingGraph recordingGraph;

  /** Keys each part of the class parameterization in the current comparison mode. */
  private ParameterizationKey parameterizationKey(Type.ClassType type) {
    return ParameterizationKey.of(type, this::typeKey);
  }

  /** Uses identity for ordinary checks and the recording keys for diagnostics. */
  private Object typeKey(@Nullable Type type) {
    return recordingGraph == null ? Equivalence.identity().wrap(type) : recordingGraph.key(type);
  }

  /**
   * A cached containment check: the LHS wildcard, RHS argument, their position, their containing
   * parameterized types, whether the bound of a type parameter makes the argument fit, and {@link
   * #byAnnotation} at the check. The position is required since after substitutions the same javac
   * wildcard object may be used in multiple positions. The containing parameterized types matter
   * since upper bounds relevant to wildcard containment checking may depend on other bounds in the
   * type, e.g., if we have {@code Pair<T extends @Nullable Object, U extends T>}. The RHS type is
   * the supertype with the base type of the LHS, so it does not show the bounds of the subclass's
   * own type parameters.
   */
  private record ContainmentKey(
      Object lhsWildcard,
      Object rhsArgument,
      int argumentIndex,
      ParameterizationKey lhsParameterization,
      ParameterizationKey rhsParameterization,
      boolean parameterBoundFits,
      boolean byAnnotation) {}

  CheckIdenticalNullabilityVisitor(
      VisitorState state,
      GenericsChecks genericsChecks,
      Config config,
      Handler handler,
      ComparisonContext context) {
    this(state, genericsChecks, config, handler, context, null);
  }

  /**
   * Creates a visitor that, where {@code mismatches} is not {@code null}, records in it each
   * comparison it rejects. A recording visitor serves a single root comparison.
   */
  CheckIdenticalNullabilityVisitor(
      VisitorState state,
      GenericsChecks genericsChecks,
      Config config,
      Handler handler,
      ComparisonContext context,
      @Nullable NullabilityMismatches mismatches) {
    this.state = state;
    this.genericsChecks = genericsChecks;
    this.config = config;
    this.handler = handler;
    this.context = context;
    this.mismatches = mismatches;
    this.recordingGraph = mismatches == null ? null : new RecordingGraph(mismatches);
  }

  /**
   * Returns whether {@code rhsType} may be assigned to {@code lhsType} as far as the nullability of
   * their type arguments goes. The nullness of the two types themselves is not compared. An array
   * is covariant in the nullness of its elements at every dimension, so an array of non-null
   * references is a subtype of an array of {@code @Nullable} ones; see <a
   * href="https://github.com/jspecify/jspecify/issues/65">jspecify/jspecify#65</a>.
   *
   * @param lhsType type for the lhs of the assignment
   * @param rhsType type for the rhs of the assignment
   */
  boolean isSubtype(Type lhsType, Type rhsType) {
    if (lhsType.isRaw()) {
      return true;
    }
    if (lhsType instanceof Type.ArrayType lhsArrayType
        && rhsType instanceof Type.ArrayType rhsArrayType) {
      NullabilityMismatches.Scope saved =
          mismatches == null ? null : mismatches.enterArrayElement(lhsArrayType, rhsArrayType);
      try {
        Type lhsComponentType = lhsArrayType.getComponentType();
        Type rhsComponentType = rhsArrayType.getComponentType();
        // an array of @Nullable references is _not_ a subtype of an array of @NonNull references
        if (genericsChecks.isNullableAnnotated(rhsComponentType)
            && !genericsChecks.isNullableAnnotated(lhsComponentType)) {
          reject(NullabilityMismatches.Relation.SUBTYPE, false, lhsComponentType, rhsComponentType);
          return false;
        }
        if (lhsComponentType instanceof Type.ArrayType
            && rhsComponentType instanceof Type.ArrayType) {
          // covariance applies at every dimension of a multi-dimensional array. An array nested
          // inside a type argument is compared by visitArrayType, since generics are not covariant
          return isSubtype(lhsComponentType, rhsComponentType);
        }
        return haveIdenticalNestedNullability(lhsComponentType, rhsComponentType);
      } finally {
        restore(saved);
      }
    }
    return haveIdenticalNestedNullability(lhsType, rhsType);
  }

  /**
   * Checks whether the nested nullness of {@code rhsType} is compatible with {@code lhsType}.
   * Wildcards use directional containment. This skips the nullness of the types themselves.
   */
  @SuppressWarnings({"ReferenceEquality", "TypeEquals"}) // deliberate reference equality check
  private boolean haveIdenticalNestedNullability(Type lhsType, Type rhsType) {
    if (lhsType == rhsType) {
      return true;
    }
    return lhsType.accept(this, rhsType);
  }

  /** Records a rejected comparison, where this visitor records them. */
  private void reject(
      NullabilityMismatches.Relation relation, boolean lhsNullable, Type lhsNode, Type rhsNode) {
    if (mismatches != null) {
      mismatches.reject(relation, lhsNullable, lhsNode, rhsNode);
    }
  }

  /** Puts back the scope an {@code enter} method of {@link #mismatches} returned. */
  private void restore(NullabilityMismatches.@Nullable Scope saved) {
    if (mismatches != null && saved != null) {
      mismatches.restore(saved);
    }
  }

  /**
   * Checks whether the nested nullability of an RHS type is compatible with an LHS class type.
   *
   * <p>The RHS is aligned with the LHS's base type before comparing type arguments. When wildcard
   * handling is enabled and the RHS itself is a wildcard or capture, the comparison continues with
   * its upper bound.
   *
   * @param lhsType class type on the left side of the comparison
   * @param rhsType type on the right side of the comparison
   * @return {@code true} if the types have compatible nested nullability, or if the comparison is
   *     intentionally skipped
   */
  @Override
  public Boolean visitClassType(Type.ClassType lhsType, Type rhsType) {
    if (rhsType instanceof NullType || rhsType.isPrimitive()) {
      return true;
    }
    if (!config.handleWildcardGenerics()) {
      // skip checking of wildcards
      if (rhsType.getKind().equals(TypeKind.WILDCARD)) {
        return true;
      }
    } else if (GenericsUtils.asWildcard(rhsType) != null) {
      Type rhsUpperBound =
          GenericsUtils.effectiveWildcardUpperBound(rhsType, state, config, handler);
      if (GenericsUtils.asWildcard(rhsUpperBound) != null) {
        // Bail out if resolving the upper bound did not produce a usable concrete bound.
        return true;
      }
      NullabilityMismatches.Scope saved =
          mismatches == null
              ? null
              : mismatches.enterUpperBounds(null, lhsType, rhsType, rhsUpperBound);
      try {
        return visitClassType(lhsType, rhsUpperBound);
      } finally {
        restore(saved);
      }
    }
    if (lhsType.isIntersection()) {
      return handleIntersectionType((Type.IntersectionClassType) lhsType, rhsType);
    }
    Types types = state.getTypes();
    // The base type of rhsType may be a subtype of lhsType's base type.  In such cases, we must
    // compare lhsType against the supertype of rhsType with a matching base type.
    Type rhsTypeAsSuper =
        TypeSubstitutionUtils.asSuper(types, rhsType, (Symbol.ClassSymbol) lhsType.tsym, config);
    if (rhsTypeAsSuper == null) {
      // Surprisingly, this can in fact occur, in cases involving raw types.  See, e.g.,
      // GenericsTests#issue1082 and https://github.com/uber/NullAway/pull/1086. Bail out.
      return true;
    }
    // bail out of checking raw types for now
    if (rhsTypeAsSuper.isRaw() || lhsType.isRaw()) {
      return true;
    }
    // This is impossible, considering the fact that standard Java subtyping succeeds before
    // running NullAway
    if (lhsType.getTypeArguments().size() != rhsTypeAsSuper.getTypeArguments().size()) {
      throw new RuntimeException(
          "Number of types arguments in " + rhsTypeAsSuper + " does not match " + lhsType);
    }
    boolean saved = byAnnotation;
    byAnnotation =
        saved
            || (config.handleWildcardGenerics()
                && !WrittenTypes.areSupertypeClausesWritten(
                    rhsType, lhsType.tsym, state, config, handler));
    try {
      return haveCompatibleTypeArguments(lhsType, rhsType, (Type.ClassType) rhsTypeAsSuper);
    } finally {
      byAnnotation = saved;
    }
  }

  /**
   * Compares the type arguments of two parameterizations of one class, and then those of their
   * enclosing types.
   *
   * @param lhsType the formal type
   * @param rhsType the actual type
   * @param rhsClassTypeAsSuper {@code rhsType} as the class of {@code lhsType}
   */
  private boolean haveCompatibleTypeArguments(
      Type.ClassType lhsType, Type rhsType, Type.ClassType rhsClassTypeAsSuper) {
    List<Type> lhsTypeArguments = lhsType.getTypeArguments();
    List<Type> rhsTypeArguments = rhsClassTypeAsSuper.getTypeArguments();
    List<Type> lhsUpperBounds = lhsTypeArguments;
    List<Type> rhsUpperBounds = rhsTypeArguments;
    ParameterizationKey lhsParameterization = null;
    ParameterizationKey rhsParameterization = null;
    if (config.handleWildcardGenerics()) {
      lhsParameterization = parameterizationKey(lhsType);
      rhsParameterization = parameterizationKey(rhsClassTypeAsSuper);
      lhsUpperBounds =
          GenericsUtils.effectiveUpperBoundsForTypeArguments(
              lhsType, state, config, handler, mismatches);
      rhsUpperBounds =
          GenericsUtils.effectiveUpperBoundsForTypeArguments(
              rhsClassTypeAsSuper, state, config, handler, mismatches);
    }
    NullabilityMismatches.Scope savedOutside =
        mismatches == null ? null : mismatches.enterClassComparison(rhsType, rhsClassTypeAsSuper);
    boolean contained = true;
    for (int i = 0; i < lhsTypeArguments.size(); i++) {
      Type lhsTypeArgument = lhsTypeArguments.get(i);
      Type lhsUpperBound = lhsUpperBounds.get(i);
      Type rhsTypeArgument = rhsTypeArguments.get(i);
      Type rhsUpperBound = rhsUpperBounds.get(i);
      NullabilityMismatches.Scope saved =
          mismatches == null ? null : mismatches.enterTypeArgument(i, lhsType, rhsClassTypeAsSuper);
      try {
        if (!typeArgumentContainedBy(
            lhsTypeArgument,
            rhsTypeArgument,
            lhsUpperBound,
            rhsUpperBound,
            i,
            lhsParameterization,
            rhsParameterization,
            lhsTypeArgument instanceof Type.WildcardType lhsWildcard
                && lhsWildcard.kind == BoundKind.EXTENDS
                && parameterBoundFits(
                    rhsType, rhsClassTypeAsSuper, rhsUpperBounds, i, lhsUpperBound))) {
          if (mismatches == null) {
            return false;
          }
          contained = false;
        }
      } finally {
        restore(saved);
      }
    }
    // If there is an enclosing type (for non-static inner classes), its type argument nullability
    // should also match.  When there is no enclosing type, getEnclosingType() returns a NoType
    // object, which gets handled by the fallback visitType() method
    // We use rhsClassTypeAsSuper here rather than rhsType, since rhsType may be a captured type
    // variable, whose getEnclosingType() returns null.
    NullabilityMismatches.Scope saved =
        mismatches == null ? null : mismatches.enterEnclosingType(lhsType, rhsClassTypeAsSuper);
    try {
      return lhsType.getEnclosingType().accept(this, rhsClassTypeAsSuper.getEnclosingType())
          && contained;
    } finally {
      restore(saved);
      // the loop above returns early only without a recorder, so this is the one exit to undo
      restore(savedOutside);
    }
  }

  /** Check identical nullability for every type in the intersection */
  private Boolean handleIntersectionType(
      Type.IntersectionClassType intersectionType, Type rhsType) {
    boolean contained = true;
    for (Type bound : intersectionType.getExplicitComponents()) {
      if (!bound.accept(this, rhsType)) {
        if (mismatches == null) {
          return false;
        }
        contained = false;
      }
    }
    return contained;
  }

  @Override
  public Boolean visitArrayType(Type.ArrayType lhsType, Type rhsType) {
    if (rhsType instanceof NullType) {
      return true;
    }
    Type lhsComponentType = lhsType.getComponentType();
    if (!(rhsType instanceof Type.ArrayType rhsArrayType)) {
      // this can happen, e.g., with captured types.  don't attempt to handle this yet.
      return true;
    }
    Type rhsComponentType = rhsArrayType.getComponentType();
    NullabilityMismatches.Scope saved =
        mismatches == null ? null : mismatches.enterArrayElement(lhsType, rhsArrayType);
    try {
      return haveIdenticalNullability(lhsComponentType, rhsComponentType);
    } finally {
      restore(saved);
    }
  }

  @Override
  public Boolean visitType(Type t, Type type) {
    return true;
  }

  /**
   * Returns whether the actual type argument on the right is contained by the formal type argument
   * on the left, following the JLS 4.5.1 notion of type-argument containment but interpreted with
   * <a href="https://jspecify.dev/docs/spec/#subtyping">JSpecify's nullability-aware subtype
   * relation</a>. Non-wildcard pairs require matching nullability annotations and recursively
   * matching nested type arguments. Wildcard formals are delegated to {@link #wildcardContains}.
   *
   * @param lhsTypeArgument the formal type argument on the left
   * @param rhsTypeArgument the actual type argument on the right whose containment is checked
   * @param lhsUpperBound the upper bound of {@code lhsTypeArgument} ({@code lhsTypeArgument} itself
   *     if not a wildcard)
   * @param rhsUpperBound the upper bound of {@code rhsTypeArgument} ({@code rhsTypeArgument} itself
   *     if not a wildcard)
   * @param argumentIndex the type argument's position in both parameterizations
   * @param lhsParameterization the LHS parameterized type, identified by its declaration, enclosing
   *     type, and type arguments; {@code null} if wildcard handling is off
   * @param rhsParameterization the RHS parameterized type, identified by its declaration, enclosing
   *     type, and type arguments; {@code null} if wildcard handling is off
   * @param parameterBoundFits the result of {@link #parameterBoundFits} for a formal {@code ?
   *     extends}
   * @return whether {@code rhsTypeArgument} is contained by {@code lhsTypeArgument}
   */
  private boolean typeArgumentContainedBy(
      Type lhsTypeArgument,
      Type rhsTypeArgument,
      Type lhsUpperBound,
      Type rhsUpperBound,
      int argumentIndex,
      @Nullable ParameterizationKey lhsParameterization,
      @Nullable ParameterizationKey rhsParameterization,
      boolean parameterBoundFits) {
    if (!config.handleWildcardGenerics()) {
      if (lhsTypeArgument.getKind().equals(TypeKind.WILDCARD)
          || rhsTypeArgument.getKind().equals(TypeKind.WILDCARD)) {
        // Preserve the pre-flag behavior of skipping wildcard-aware checks entirely.
        return true;
      }
    } else {
      // Do not use GenericsUtils.asWildcard() for the LHS. A captured LHS is a type variable, not a
      // wildcard formal; unwrapping it can repeatedly expand recursive upper bounds (for example,
      // F-bounded type parameters) as containment delegates back into subtype checking.  See test
      // com.uber.nullaway.jspecify.WildcardTests.capturedLhsWithFBoundedTypeParametersDoesNotRecurse
      Type.WildcardType lhsWildcard =
          lhsTypeArgument instanceof Type.WildcardType wildcardType ? wildcardType : null;
      Type.WildcardType rhsWildcard = GenericsUtils.asWildcard(rhsTypeArgument);
      if (lhsWildcard != null) {
        return wildcardContains(
            lhsWildcard,
            lhsUpperBound,
            rhsTypeArgument,
            rhsUpperBound,
            new ContainmentKey(
                typeKey(lhsWildcard),
                typeKey(rhsTypeArgument),
                argumentIndex,
                castToNonNull(lhsParameterization),
                castToNonNull(rhsParameterization),
                parameterBoundFits,
                byAnnotation));
      }
      if (rhsWildcard != null) {
        // This case should only arise when generic method invocation inference / capture conversion
        // lets a wildcard actual argument flow into a non-wildcard formal type argument, e.g.,
        // passing Foo<? extends T> to <U> void m(Foo<U>). We do not yet support wildcard inference.
        // For non-inference assignment / return / parameter checks, javac rejects these conversions
        // before NullAway runs.
        // TODO: Add proper support when inference for wildcards is implemented.
        return true;
      }
    }
    return haveIdenticalNullability(lhsTypeArgument, rhsTypeArgument);
  }

  /**
   * Returns whether two types have identical top-level nullability and compatible nested
   * nullability.
   */
  private boolean haveIdenticalNullability(Type lhsType, Type rhsType) {
    boolean isLHSNullableAnnotated = genericsChecks.isNullableAnnotated(lhsType);
    boolean isRHSNullableAnnotated = genericsChecks.isNullableAnnotated(rhsType);
    if (isLHSNullableAnnotated != isRHSNullableAnnotated) {
      reject(NullabilityMismatches.Relation.SAME, isLHSNullableAnnotated, lhsType, rhsType);
      return false;
    }
    if (recordingGraph == null) {
      return lhsType.accept(this, rhsType);
    }
    return recordingGraph.compareConcrete(
        lhsType, rhsType, byAnnotation, () -> lhsType.accept(this, rhsType));
  }

  /**
   * Handles JLS 4.5.1 type-argument containment for wildcard formal type arguments, using
   * NullAway's nullability-aware subtype relation in place of plain Java subtyping. A formal {@code
   * ? extends S} contains actual arguments whose upper bound is a subtype of {@code S}; a formal
   * {@code ? super S} contains concrete actuals {@code T} and wildcard actuals {@code ? super T}
   * when {@code S <: T}; and a formal {@code ?} is treated as {@code ? extends B}, where {@code B}
   * is the corresponding type variable's upper bound. The top-level nullness of each subtype check
   * is {@link #isNullnessSubtype}, which judges a type variable by its declared bounds except where
   * {@link #byAnnotation} is true.
   *
   * @param lhsWildcard the formal wildcard type argument on the left
   * @param lhsUpperBound the upper bound of {@code lhsWildcard}
   * @param rhsTypeArgument the actual type argument on the right whose containment is checked
   * @param rhsUpperBound the upper bound of {@code rhsTypeArgument}
   * @param key identifies this comparison: {@code lhsWildcard}, {@code rhsTypeArgument}, their
   *     position, and the parameterized types that contain them, before their bounds are computed
   * @return whether {@code lhsWildcard} contains {@code rhsTypeArgument}. A check repeated within
   *     the same outermost wildcard check returns {@code true} without running again, as {@link
   *     #provisionalWildcardComparisons} explains; in a recording visitor every repeated check
   *     does, as {@link RecordingGraph#compareWildcard} explains.
   */
  private boolean wildcardContains(
      Type.WildcardType lhsWildcard,
      Type lhsUpperBound,
      Type rhsTypeArgument,
      Type rhsUpperBound,
      ContainmentKey key) {
    if (recordingGraph != null) {
      return recordingGraph.compareWildcard(
          lhsWildcard,
          rhsTypeArgument,
          key,
          () ->
              compareBounds(
                  lhsWildcard,
                  lhsUpperBound,
                  rhsTypeArgument,
                  rhsUpperBound,
                  key.parameterBoundFits()));
    }
    if (successfulWildcardComparisons != null && successfulWildcardComparisons.contains(key)) {
      return true;
    }
    boolean outermost = false;
    if (provisionalWildcardComparisons == null) {
      provisionalWildcardComparisons = new HashSet<>();
      outermost = true;
    }
    Set<ContainmentKey> provisional = provisionalWildcardComparisons;
    if (activeWildcardComparisons == null) {
      activeWildcardComparisons = new IdentityHashMap<>();
    }
    IdentityHashMap<Type.WildcardType, Set<Type>> active = activeWildcardComparisons;
    Set<Type> activeRhsArguments = active.get(lhsWildcard);
    if (activeRhsArguments != null && activeRhsArguments.contains(rhsTypeArgument)) {
      return true;
    }
    if (!provisional.add(key)) {
      return true;
    }
    if (activeRhsArguments == null) {
      activeRhsArguments = Collections.newSetFromMap(new IdentityHashMap<>());
      active.put(lhsWildcard, activeRhsArguments);
    }
    activeRhsArguments.add(rhsTypeArgument);
    try {
      boolean result =
          compareBounds(
              lhsWildcard, lhsUpperBound, rhsTypeArgument, rhsUpperBound, key.parameterBoundFits());
      // A nested success may rely on an unfinished check. It can be reused outside this comparison
      // only if the outer check passes.
      if (outermost && result) {
        if (successfulWildcardComparisons == null) {
          successfulWildcardComparisons = new HashSet<>();
        }
        successfulWildcardComparisons.addAll(provisional);
      }
      return result;
    } finally {
      activeRhsArguments.remove(rhsTypeArgument);
      if (activeRhsArguments.isEmpty()) {
        active.remove(lhsWildcard);
      }
      if (outermost) {
        provisionalWildcardComparisons = null;
      }
    }
  }

  /** Checks the bound selected by the formal wildcard in both visitor modes. */
  private boolean compareBounds(
      Type.WildcardType lhsWildcard,
      Type lhsUpperBound,
      Type rhsTypeArgument,
      Type rhsUpperBound,
      boolean parameterBoundFits) {
    return switch (lhsWildcard.kind) {
      case UNBOUND -> {
        boolean saved = byAnnotation;
        byAnnotation = true;
        try {
          yield upperBoundContains(
              lhsWildcard, lhsUpperBound, rhsTypeArgument, rhsUpperBound, parameterBoundFits);
        } finally {
          byAnnotation = saved;
        }
      }
      case EXTENDS ->
          upperBoundContains(
              lhsWildcard, lhsUpperBound, rhsTypeArgument, rhsUpperBound, parameterBoundFits);
      case SUPER -> superWildcardContains(lhsWildcard, rhsTypeArgument);
    };
  }

  /**
   * Returns whether the upper bound of the actual type argument on the right is a subtype of the
   * upper bound of the formal {@code ? extends S} or {@code ?} on the left. Where {@code
   * parameterBoundFits} is true, the nullness of the actual's upper bound itself is not compared.
   */
  private boolean upperBoundContains(
      Type.WildcardType lhsWildcard,
      Type lhsUpperBound,
      Type rhsTypeArgument,
      Type rhsUpperBound,
      boolean parameterBoundFits) {
    NullabilityMismatches.Scope saved =
        mismatches == null
            ? null
            : mismatches.enterUpperBounds(
                lhsWildcard,
                lhsUpperBound,
                GenericsUtils.asWildcard(rhsTypeArgument) == null ? null : rhsTypeArgument,
                rhsUpperBound);
    try {
      Type lowerBound = capturedLowerBound(lhsWildcard.getExtendsBound());
      if (lowerBound != null
          && isNullnessSubtype(
              rhsUpperBound, operatorOf(rhsUpperBound), lowerBound, operatorOf(lowerBound))) {
        // a subtype of the lower bound of a capture is a subtype of the capture
        return isSubtype(lowerBound, rhsUpperBound);
      }
      return typeArgumentSubtype(
          lhsUpperBound,
          rhsUpperBound,
          parameterBoundFits ? NullnessOperator.UNSPECIFIED : operatorOf(rhsUpperBound));
    } finally {
      restore(saved);
    }
  }

  /**
   * Returns {@code S} where {@code type} is the capture of a {@code ? super S}, and {@code null}
   * for any other type.
   */
  private static @Nullable Type capturedLowerBound(@Nullable Type type) {
    Type lowerBound = type instanceof Type.CapturedType capture ? capture.getLowerBound() : null;
    return lowerBound instanceof NullType ? null : lowerBound;
  }

  /**
   * The <a href="https://jspecify.dev/docs/spec/#nullness-operator">JSpecify nullness operator</a>
   * of a type usage: what the usage says about null beyond what its base type says.
   */
  enum NullnessOperator {
    /** The usage is annotated {@code @Nullable}, in the code or by NullAway. */
    UNION_NULL,
    /** The usage is annotated {@code @NonNull}, in the code or by NullAway. */
    MINUS_NULL,
    /** The usage carries no nullness annotation and takes the nullness of its base type. */
    NO_CHANGE,
    /**
     * The comparison does not decide the usage's nullness, since another check owns the question.
     * {@link #upperBoundContains} assigns it only to the subtype, the upper bound of an actual type
     * argument, and {@link #isNullExclusive} reads it as excluding null: the specification's "some
     * world" rule accepts a subtype where any choice for an unspecified operator does, and {@link
     * #MINUS_NULL} is always one that does.
     */
    UNSPECIFIED
  }

  private NullnessOperator operatorOf(Type type) {
    if (genericsChecks.isNullableAnnotated(type)) {
      return NullnessOperator.UNION_NULL;
    }
    if (Nullness.hasNonNullAnnotation(type.getAnnotationMirrors().stream(), config)) {
      return NullnessOperator.MINUS_NULL;
    }
    return NullnessOperator.NO_CHANGE;
  }

  /**
   * Returns whether the bound of a type parameter makes an actual type argument fit a formal {@code
   * ? extends}, although the actual's effective upper bound alone may not. That bound is a type
   * variable or an intersection, without a nullness annotation. The capture of a wildcard has the
   * bounds of the parameter it instantiates as well, with the other type arguments substituted, so
   * {@code ? extends T} excludes null as the {@code B} of a {@code Pair<Object, ? extends T>} for
   * {@code Pair<A, B extends A>}.
   *
   * <p>The parameter is that of the compared class or, where a subclass passes its own parameter on
   * to it, that of the subclass or of a class that encloses it: {@code X} for a {@code
   * NonNullList<X> extends ArrayList<X>} that is compared as a {@code List}. Whether an actual that
   * is not a wildcard is a well-formed instantiation of the parameter is a check of its own
   * (#1946).
   *
   * @param actualType the actual type
   * @param asSuper {@code actualType} as the class of the formal type
   * @param upperBounds the effective upper bounds of the type arguments of {@code asSuper}
   * @param index the position of the type argument in {@code asSuper}
   * @param formalUpperBound the upper bound of the formal wildcard
   */
  private boolean parameterBoundFits(
      Type actualType,
      Type.ClassType asSuper,
      List<Type> upperBounds,
      int index,
      Type formalUpperBound) {
    Type upperBound = upperBounds.get(index);
    if (!(upperBound instanceof Type.TypeVar || upperBound.isIntersection())
        || operatorOf(upperBound) != NullnessOperator.NO_CHANGE) {
      return false;
    }
    if (parameterBoundFits(asSuper, upperBounds, index, formalUpperBound)) {
      return true;
    }
    Types types = state.getTypes();
    if (!(types.skipTypeVars(actualType, false) instanceof Type.ClassType subclass)
        || subclass.tsym.equals(asSuper.tsym)) {
      return false;
    }
    Type declaredArgument =
        castToNonNull(types.asSuper(subclass.tsym.type, asSuper.tsym))
            .getTypeArguments()
            .get(index);
    for (Type enclosing = subclass;
        enclosing instanceof Type.ClassType declaring;
        enclosing = declaring.getEnclosingType()) {
      int ownIndex = declaring.tsym.type.getTypeArguments().indexOf(declaredArgument);
      if (ownIndex >= 0) {
        return parameterBoundFits(
            declaring,
            GenericsUtils.effectiveUpperBoundsForTypeArguments(
                declaring, state, config, handler, null),
            ownIndex,
            formalUpperBound);
      }
    }
    return false;
  }

  /**
   * Returns whether the declared bound of the type parameter at {@code index} excludes null, or is
   * another type parameter of the class whose argument in {@code type} fits {@code
   * formalUpperBound} by {@link #isNullnessSubtype} or by the bound of its own parameter.
   *
   * @param upperBounds the effective upper bounds of the type arguments of {@code type}
   */
  private boolean parameterBoundFits(
      Type.ClassType type, List<Type> upperBounds, int index, Type formalUpperBound) {
    List<Type> parameters = type.tsym.type.getTypeArguments();
    Type.TypeVar parameter = (Type.TypeVar) parameters.get(index);
    if (!GenericsUtils.upperBoundIsNullable(parameter.asElement(), config, handler, state)) {
      return true;
    }
    int sibling = parameters.indexOf(parameter.getUpperBound());
    if (sibling < 0
        || GenericsUtils.declaredBoundIsExplicitlyNullable(
            parameter.asElement(), config, handler, state)) {
      return false;
    }
    Type siblingBound = upperBounds.get(sibling);
    return isNullnessSubtype(
            siblingBound, operatorOf(siblingBound), formalUpperBound, operatorOf(formalUpperBound))
        || parameterBoundFits(type, upperBounds, sibling, formalUpperBound);
  }

  /**
   * Returns whether the check treats a value of the type as null-exclusive: never null under any
   * instantiation of the type variables in scope, or of unspecified nullness, which the check reads
   * leniently. A type variable that unannotated code declares without an explicitly nullable bound
   * is of unspecified nullness too. Null-exclusiveness holds for {@link
   * NullnessOperator#MINUS_NULL} and {@link NullnessOperator#UNSPECIFIED}, never for {@link
   * NullnessOperator#UNION_NULL}, and for {@link NullnessOperator#NO_CHANGE} where the type is one
   * of these:
   *
   * <ul>
   *   <li>a wildcard {@code ? extends S} or a capture of one, where {@code S} is null-exclusive;
   *   <li>a type variable or a capture whose bound is not explicitly nullable, as {@link
   *       GenericsUtils#useBoundIsExplicitlyNullable} decides;
   *   <li>an intersection with a null-exclusive explicit element, as the bound of a capture or the
   *       least upper bound of the branches of a conditional expression can be;
   *   <li>any other type: a class, an array, {@code ?}, or {@code ? super S}.
   * </ul>
   */
  private boolean isNullExclusive(Type type, NullnessOperator operator) {
    return switch (operator) {
      case UNION_NULL -> false;
      case MINUS_NULL, UNSPECIFIED -> true;
      case NO_CHANGE -> {
        Type wildcardBound = extendsBound(type);
        if (wildcardBound != null) {
          if (isNullExclusive(wildcardBound, writtenOperatorOf(wildcardBound))) {
            yield true;
          }
          // a capture also has the bound of the type parameter it instantiates
          if (!(type instanceof Type.CapturedType)) {
            yield false;
          }
        }
        if (type instanceof Type.TypeVar typeVar) {
          yield !GenericsUtils.useBoundIsExplicitlyNullable(typeVar, config, handler, state);
        }
        if (type instanceof Type.IntersectionClassType intersection) {
          yield intersection.getExplicitComponents().stream()
              .anyMatch(component -> isNullExclusive(component, operatorOf(component)));
        }
        yield true;
      }
    };
  }

  /**
   * Returns the bound {@code S} of a wildcard {@code ? extends S} or of a capture of one, with the
   * annotations written on it, which javac can drop from the bound of the captured type variable.
   * Returns {@code null} for any other type, and where no usable bound can be computed.
   */
  private @Nullable Type extendsBound(Type type) {
    Type.WildcardType wildcard = GenericsUtils.asWildcard(type);
    if (wildcard == null || wildcard.kind != BoundKind.EXTENDS) {
      return null;
    }
    Type bound = GenericsUtils.effectiveWildcardUpperBound(type, state, config, handler);
    return GenericsUtils.asWildcard(bound) == null ? bound : null;
  }

  /**
   * Returns the operator of {@code type}, where a {@code @NonNull} that inference added counts as
   * no annotation.
   */
  private NullnessOperator writtenOperatorOf(Type type) {
    return GenericsUtils.hasSyntheticNonNull(type) ? NullnessOperator.NO_CHANGE : operatorOf(type);
  }

  /**
   * Returns whether the type reaches the type variable {@code target} through upper bounds none of
   * which is itself nullable, as {@link GenericsUtils#useBoundIsNullableItself} decides: the
   * specification's nullness-subtype-establishing path, which makes {@code S} a subtype of {@code
   * T} for {@code <S extends T>} and {@code <S extends @NonNull T>} but not for {@code <S
   * extends @Nullable T>}. The path may pass through any element of an intersection, so a capture
   * bounded by {@code T & @Nullable Runnable} reaches {@code T}. Returns {@code false} where no
   * chain of bounds reaches {@code target}, as for a {@code target} declared by another method.
   */
  private boolean hasSubtypeEstablishingPath(
      Type type, NullnessOperator operator, Type.TypeVar target) {
    if (operator == NullnessOperator.UNION_NULL) {
      return false;
    }
    if (type instanceof Type.IntersectionClassType intersection) {
      return intersection.getExplicitComponents().stream()
          .anyMatch(
              component -> hasSubtypeEstablishingPath(component, operatorOf(component), target));
    }
    if (!(type instanceof Type.TypeVar typeVar)) {
      Type wildcardBound = extendsBound(type);
      return wildcardBound != null
          && hasSubtypeEstablishingPath(wildcardBound, operatorOf(wildcardBound), target);
    }
    if (typeVar.tsym.equals(target.tsym)) {
      return true;
    }
    if (!(typeVar instanceof Type.CapturedType) && !GenericsUtils.hasSubstitutedBound(typeVar)) {
      return GenericsUtils.declaredBoundsReach(
          typeVar.asElement(), target.asElement(), config, handler, state);
    }
    if (GenericsUtils.useBoundIsNullableItself(typeVar, config, handler, state)) {
      return false;
    }
    return hasSubtypeEstablishingPath(typeVar.getUpperBound(), NullnessOperator.NO_CHANGE, target);
  }

  /**
   * Returns whether {@code subtype} is a <a
   * href="https://jspecify.dev/docs/spec/#nullness-subtyping">JSpecify nullness subtype</a> of
   * {@code supertype}, judged at the top level only. That holds where {@code supertype} is
   * annotated {@code @Nullable}, where {@code subtype} is null-exclusive, or where {@code
   * supertype} is a type variable, not written {@code @NonNull}, that {@code subtype} reaches
   * through bounds none of which is itself nullable. Nested type arguments are compared by the
   * caller.
   *
   * <p>Where either side is one of {@link ComparisonContext#uninferredTypeVariables} without an
   * annotation, the bounds of both sides are ignored, and only a {@code subtype} annotated
   * {@code @Nullable} fails. The same holds for a {@code supertype} that inference made non-null by
   * default ({@link ConstraintSolver.InferredNullability#NONNULL_BY_DEFAULT}), and where {@link
   * #byAnnotation} is true or {@link ComparisonContext#typesAreWritten} is false.
   */
  private boolean isNullnessSubtype(
      Type subtype,
      NullnessOperator subtypeOperator,
      Type supertype,
      NullnessOperator supertypeOperator) {
    if (isUninferredTypeVariable(subtype, subtypeOperator)
        || isUninferredTypeVariable(supertype, supertypeOperator)
        || GenericsUtils.isNonNullByDefault(supertype)) {
      return subtypeOperator != NullnessOperator.UNION_NULL;
    }
    if (supertypeOperator == NullnessOperator.UNION_NULL
        || isNullExclusive(subtype, subtypeOperator)) {
      return true;
    }
    if (supertype instanceof Type.TypeVar target
        && supertypeOperator != NullnessOperator.MINUS_NULL
        && hasSubtypeEstablishingPath(subtype, subtypeOperator, target)) {
      return true;
    }
    return subtypeOperator != NullnessOperator.UNION_NULL
        && (byAnnotation || !context.typesAreWritten().getAsBoolean());
  }

  /**
   * Returns whether {@code type} is a type variable, written without a nullness annotation, that
   * NullAway does not infer at the call or method reference being checked.
   */
  private boolean isUninferredTypeVariable(Type type, NullnessOperator operator) {
    return operator == NullnessOperator.NO_CHANGE
        && context.uninferredTypeVariables().contains(type.tsym);
  }

  /**
   * Returns whether a formal {@code ? super S} contains the actual type argument on the right. For
   * concrete actuals {@code T} and wildcard actuals {@code ? super T}, containment holds when
   * {@code S <: T}, interpreted with NullAway's nullability-aware subtype relation.
   */
  private boolean superWildcardContains(Type.WildcardType lhsWildcard, Type rhsTypeArgument) {
    // caller must ensure that lhsWildcard has a super bound
    Type lhsBound = castToNonNull(lhsWildcard.getSuperBound());
    Type.WildcardType rhsWildcard = GenericsUtils.asWildcard(rhsTypeArgument);
    if (rhsWildcard != null && rhsWildcard.kind != BoundKind.SUPER) {
      // This case cannot occur outside of inference: if the rhs is ? extends T, that is never
      // assignable to ? super S, since the rhs could be an arbitrary subtype of T (which may be a
      // subtype of S).
      // TODO handle when we implement inference
      return true;
    }
    Type rhsBound =
        rhsWildcard == null ? rhsTypeArgument : castToNonNull(rhsWildcard.getSuperBound());
    NullabilityMismatches.Scope saved =
        mismatches == null
            ? null
            : mismatches.enterLowerBounds(
                lhsWildcard, lhsBound, rhsWildcard == null ? null : rhsTypeArgument, rhsBound);
    try {
      return typeArgumentSubtype(rhsBound, lhsBound, operatorOf(lhsBound));
    } finally {
      restore(saved);
    }
  }

  /**
   * Returns whether {@code rhsType} is a nullability-aware subtype of {@code lhsType}. For a formal
   * {@code ?} or {@code ? extends}, {@code rhsType} is the actual's upper bound. For a formal
   * {@code ? super S}, {@code rhsType} is {@code S} and {@code lhsType} is the actual, or its lower
   * bound where the actual is a {@code ? super} wildcard. The top level is checked by {@link
   * #isNullnessSubtype}, and nested type arguments by {@link #isSubtype}.
   *
   * @param lhsType the supertype
   * @param rhsType the subtype
   * @param rhsOperator the nullness operator of {@code rhsType}, which the caller may have relaxed
   *     to {@link NullnessOperator#UNSPECIFIED}
   */
  private boolean typeArgumentSubtype(Type lhsType, Type rhsType, NullnessOperator rhsOperator) {
    if (!isNullnessSubtype(rhsType, rhsOperator, lhsType, operatorOf(lhsType))) {
      reject(NullabilityMismatches.Relation.SUBTYPE, false, lhsType, rhsType);
      return false;
    }
    return isSubtype(lhsType, rhsType);
  }
}
