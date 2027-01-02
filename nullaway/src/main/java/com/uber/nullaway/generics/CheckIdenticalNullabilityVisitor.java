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
import com.google.errorprone.VisitorState;
import com.sun.tools.javac.code.BoundKind;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.code.Types;
import com.uber.nullaway.Config;
import com.uber.nullaway.generics.ClassDeclarationNullnessAnnotUtils.AnnotatedSupertypes;
import com.uber.nullaway.handlers.Handler;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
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

  /**
   * For computing all the possible annotated views of a supertype (through different inheritance
   * paths)
   */
  private final @Nullable AnnotatedSupertypes overrideSupertypes;

  /** Where to record each rejected comparison, or {@code null} to return at the first one. */
  private final @Nullable NullabilityMismatches mismatches;

  /** Successful containment checks, reusable for the lifetime of this visitor. */
  private @Nullable Set<ContainmentKey> successfulWildcardComparisons;

  /**
   * Records wildcard containment checks started during the current outermost wildcard comparison.
   *
   * <p>If the visitor reaches a recorded {@link ContainmentKey} again, it returns {@code true}
   * immediately for that occurrence. The original check can still fail and reject the current
   * inheritance path or the outermost wildcard comparison.
   */
  private @Nullable ProvisionalContainment provisionalWildcardComparisons;

  /**
   * Tracks provisional wildcard comparisons while trying inheritance paths to the same supertype.
   *
   * <p>A later path may need a comparison recorded by an earlier path that failed. Rolling back the
   * failed path's entries lets the visitor evaluate that comparison again.
   */
  private static final class ProvisionalContainment {
    private final Set<ContainmentKey> keys = new HashSet<>();
    private final Deque<ContainmentKey> additions = new ArrayDeque<>();

    /** Adds a new provisional check and records its position for rollback. */
    private boolean add(ContainmentKey key) {
      if (!keys.add(key)) {
        return false;
      }
      additions.add(key);
      return true;
    }

    /** Drops checks added since the failed inheritance path's checkpoint. */
    private void rollback(int checkpoint) {
      while (additions.size() != checkpoint) {
        keys.remove(additions.removeLast());
      }
    }
  }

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
   * A cached containment check: the LHS wildcard, RHS argument, their position, and their
   * containing parameterized types. The position is required since after substitutions the same
   * javac wildcard object may be used in multiple positions. The containing parameterized types
   * matter since upper bounds relevant to wildcard containment checking may depend on other bounds
   * in the type, e.g., if we have {@code Pair<T extends @Nullable Object, U extends T>}.
   */
  private record ContainmentKey(
      Object lhsWildcard,
      Object rhsArgument,
      int argumentIndex,
      ParameterizationKey lhsParameterization,
      ParameterizationKey rhsParameterization) {}

  CheckIdenticalNullabilityVisitor(
      VisitorState state, GenericsChecks genericsChecks, Config config, Handler handler) {
    this(state, genericsChecks, config, handler, null);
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
      @Nullable NullabilityMismatches mismatches) {
    this(state, genericsChecks, config, handler, mismatches, null);
  }

  /**
   * Creates an override visitor that compares inherited views in their declaration scopes. When
   * comparing a bare wildcard, the visitor takes the effective upper bound's nullness defaults from
   * the formal type parameter's declaration.
   *
   * @param prepareSupertype supplies each direct supertype clause with the nullness of the scope
   *     where it was declared
   */
  static CheckIdenticalNullabilityVisitor forOverride(
      VisitorState state,
      GenericsChecks genericsChecks,
      Config config,
      Handler handler,
      BiFunction<Symbol.ClassSymbol, Type, Type> prepareSupertype) {
    return new CheckIdenticalNullabilityVisitor(
        state,
        genericsChecks,
        config,
        handler,
        null,
        new AnnotatedSupertypes(state.getTypes(), config, prepareSupertype));
  }

  /** Creates a visitor with the comparison rules for its caller. */
  private CheckIdenticalNullabilityVisitor(
      VisitorState state,
      GenericsChecks genericsChecks,
      Config config,
      Handler handler,
      @Nullable NullabilityMismatches mismatches,
      @Nullable AnnotatedSupertypes overrideSupertypes) {
    this.state = state;
    this.genericsChecks = genericsChecks;
    this.config = config;
    this.handler = handler;
    this.overrideSupertypes = overrideSupertypes;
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
            && !genericsChecks.isNullableAnnotated(lhsComponentType)
            && !UnspecifiedNullness.eitherUnspecified(lhsComponentType, rhsComponentType)) {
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
    return checkClassSubtype(lhsType, rhsType) == null;
  }

  /**
   * Checks whether {@code rhsType} is a subtype of {@code lhsType} with respect to nested nullness.
   * The LHS must be a non-intersection class or interface type, and any RHS wildcard or capture
   * must already be resolved.
   *
   * @return a rejected supertype view for diagnostics when every view fails, or {@code null} when a
   *     view passes or the comparison is skipped
   */
  Type.@Nullable ClassType checkClassSubtype(Type.ClassType lhsType, Type rhsType) {
    if (lhsType.isRaw()) {
      return null;
    }
    List<Type> views = supertypeViews(rhsType, (Symbol.ClassSymbol) lhsType.tsym);
    if (views.isEmpty()) {
      return null;
    }
    var lhs = classArguments(lhsType);
    var provisional = provisionalWildcardComparisons;
    int checkpoint = provisional == null ? 0 : provisional.additions.size();
    for (Type view : views) {
      if (view.isRaw() || compatibleView(lhsType, rhsType, (Type.ClassType) view, lhs)) {
        return null;
      }
      if (provisional != null) {
        provisional.rollback(checkpoint);
      }
    }
    // failed to find a compatible view; return some view for diagnostic purposes
    return (Type.ClassType) views.get(0);
  }

  /** Resolves all annotated paths in an override and uses the ordinary view elsewhere. */
  private List<Type> supertypeViews(Type rhsType, Symbol.ClassSymbol owner) {
    Types types = state.getTypes();
    if (overrideSupertypes != null
        && types.skipTypeVars(rhsType, false) instanceof Type.ClassType subtype
        && !subtype.tsym
            .equals( // mutant: equivalent RemoveConditionalMutator_EQUAL_IF -- Same view.
                owner)) {
      return overrideSupertypes.get(subtype, owner);
    }
    Type view = TypeSubstitutionUtils.asSuper(types, rhsType, owner, config);
    return view == null ? List.of() : List.of(view);
  }

  /** The comparison inputs for one parameterized class, shared across alternative RHS views. */
  private record ClassArguments(
      List<Type> arguments,
      List<Type> upperBounds,
      @Nullable ParameterizationKey parameterization) {}

  /** Resolves the effective bounds and cache key needed to compare a class's type arguments. */
  private ClassArguments classArguments(Type.ClassType type) {
    List<Type> arguments = type.getTypeArguments();
    if (!config.handleWildcardGenerics()) {
      return new ClassArguments(arguments, arguments, null);
    }
    var parameterization = parameterizationKey(type);
    return new ClassArguments(
        arguments,
        GenericsUtils.effectiveUpperBoundsForTypeArguments(
            type, state, config, handler, mismatches, overrideSupertypes != null),
        parameterization);
  }

  /** Compares one RHS view with the LHS of the same base type. */
  private boolean compatibleView(
      Type.ClassType lhsType, Type rhsType, Type.ClassType view, ClassArguments lhs) {
    var rhs = classArguments(view);
    int arity = lhs.arguments().size();
    if (arity != rhs.arguments().size()) { // diff-coverage: ignore -- Same declaration.
      throw new RuntimeException(
          "Number of type arguments in " + view + " does not match " + lhsType);
    }
    NullabilityMismatches.Scope savedOutside =
        mismatches == null ? null : mismatches.enterClassComparison(rhsType, view);
    boolean contained = true;
    for (int i = 0; i < arity; i++) {
      NullabilityMismatches.Scope saved =
          mismatches == null ? null : mismatches.enterTypeArgument(i, lhsType, view);
      try {
        if (!typeArgumentContainedBy(
            lhs.arguments().get(i),
            rhs.arguments().get(i),
            lhs.upperBounds().get(i),
            rhs.upperBounds().get(i),
            i,
            lhs.parameterization(),
            rhs.parameterization())) {
          if (mismatches == null) {
            return false; // mutant: equivalent BooleanFalseReturnValsMutator -- Already false.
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
    // We use view here rather than rhsType, since rhsType may be a captured type
    // variable, whose getEnclosingType() returns null.
    NullabilityMismatches.Scope saved =
        mismatches == null ? null : mismatches.enterEnclosingType(lhsType, view);
    try {
      boolean enclosingMatches = lhsType.getEnclosingType().accept(this, view.getEnclosingType());
      return enclosingMatches && contained;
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
      return haveCompatibleNullability(lhsComponentType, rhsComponentType);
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
   * relation</a>. Non-wildcard pairs require matching nullability at each component where both
   * types specify it. Wildcard formals are delegated to {@link #wildcardContains}.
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
   * @return whether {@code rhsTypeArgument} is contained by {@code lhsTypeArgument}
   */
  private boolean typeArgumentContainedBy(
      Type lhsTypeArgument,
      Type rhsTypeArgument,
      Type lhsUpperBound,
      Type rhsUpperBound,
      int argumentIndex,
      @Nullable ParameterizationKey lhsParameterization,
      @Nullable ParameterizationKey rhsParameterization) {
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
                castToNonNull(rhsParameterization)));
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
    return haveCompatibleNullability(lhsTypeArgument, rhsTypeArgument);
  }

  /**
   * Returns whether the two types have compatible nested nullability and either match at the top
   * level or have unspecified top-level nullness on either side.
   */
  private boolean haveCompatibleNullability(Type lhsType, Type rhsType) {
    boolean isLHSNullableAnnotated = genericsChecks.isNullableAnnotated(lhsType);
    boolean isRHSNullableAnnotated = genericsChecks.isNullableAnnotated(rhsType);
    if (isLHSNullableAnnotated != isRHSNullableAnnotated
        && !UnspecifiedNullness.eitherUnspecified(lhsType, rhsType)) {
      reject(NullabilityMismatches.Relation.SAME, isLHSNullableAnnotated, lhsType, rhsType);
      return false;
    }
    if (recordingGraph == null) {
      return lhsType.accept(this, rhsType);
    }
    return recordingGraph.compareConcrete(lhsType, rhsType, () -> lhsType.accept(this, rhsType));
  }

  /**
   * Handles JLS 4.5.1 type-argument containment for wildcard formal type arguments, using
   * NullAway's nullability-aware subtype relation in place of plain Java subtyping. A formal {@code
   * ? extends S} contains actual arguments whose upper bound is a subtype of {@code S}; a formal
   * {@code ? super S} contains concrete actuals {@code T} and wildcard actuals {@code ? super T}
   * when {@code S <: T}. A bare wildcard uses its effective upper bound for structural comparison.
   * An unspecified nullness marker on either wildcard lets the compared upper bounds differ in
   * top-level nullness while their nested components are still checked.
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
          () -> compareBounds(lhsWildcard, lhsUpperBound, rhsTypeArgument, rhsUpperBound));
    }
    if (successfulWildcardComparisons != null && successfulWildcardComparisons.contains(key)) {
      return true;
    }
    boolean outermost = false;
    if (provisionalWildcardComparisons == null) {
      provisionalWildcardComparisons = new ProvisionalContainment();
      outermost = true;
    }
    ProvisionalContainment provisional = provisionalWildcardComparisons;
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
      boolean result = compareBounds(lhsWildcard, lhsUpperBound, rhsTypeArgument, rhsUpperBound);
      // A nested success may rely on an unfinished check. It can be reused outside this comparison
      // only if the outer check passes.
      if (outermost && result) {
        if (successfulWildcardComparisons == null) {
          successfulWildcardComparisons = new HashSet<>();
        }
        successfulWildcardComparisons.addAll(provisional.keys);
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
      Type.WildcardType lhsWildcard, Type lhsUpperBound, Type rhsTypeArgument, Type rhsUpperBound) {
    return switch (lhsWildcard.kind) {
      case UNBOUND, EXTENDS ->
          upperBoundContains(lhsWildcard, lhsUpperBound, rhsTypeArgument, rhsUpperBound);
      case SUPER -> superWildcardContains(lhsWildcard, rhsTypeArgument);
    };
  }

  /**
   * Returns whether the upper bound of the actual type argument on the right is a subtype of the
   * upper bound of the formal {@code ? extends S} or {@code ?} on the left.
   */
  private boolean upperBoundContains(
      Type.WildcardType lhsWildcard, Type lhsUpperBound, Type rhsTypeArgument, Type rhsUpperBound) {
    Type.WildcardType rhsWildcard = GenericsUtils.asWildcard(rhsTypeArgument);
    NullabilityMismatches.Scope saved =
        mismatches == null
            ? null
            : mismatches.enterUpperBounds(
                lhsWildcard,
                lhsUpperBound,
                rhsWildcard == null ? null : rhsTypeArgument,
                rhsUpperBound);
    try {
      boolean unspecifiedBound =
          UnspecifiedNullness.isUnspecified(lhsWildcard)
              || (rhsWildcard != null && UnspecifiedNullness.isUnspecified(rhsWildcard));
      return typeArgumentSubtype(lhsUpperBound, rhsUpperBound, unspecifiedBound);
    } finally {
      restore(saved);
    }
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
      return typeArgumentSubtype(rhsBound, lhsBound, false);
    } finally {
      restore(saved);
    }
  }

  /**
   * Returns whether the actual type argument on the right is a nullability-aware subtype of the
   * formal type argument on the left. The check rejects flows from nullable to non-null unless
   * either type or its implicit wildcard bound has unspecified nullness. It then compares nested
   * components with {@link #isSubtype}.
   */
  private boolean typeArgumentSubtype(Type lhsType, Type rhsType, boolean unspecifiedBound) {
    boolean isLHSNullableAnnotated = genericsChecks.isNullableAnnotated(lhsType);
    boolean isRHSNullableAnnotated = genericsChecks.isNullableAnnotated(rhsType);
    if (isRHSNullableAnnotated
        && !isLHSNullableAnnotated
        && !unspecifiedBound
        && !UnspecifiedNullness.eitherUnspecified(lhsType, rhsType)) {
      reject(NullabilityMismatches.Relation.SUBTYPE, false, lhsType, rhsType);
      return false;
    }
    return isSubtype(lhsType, rhsType);
  }
}
