package com.uber.nullaway.generics;

import static com.uber.nullaway.NullabilityUtil.castToNonNull;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Equivalence;
import com.google.errorprone.VisitorState;
import com.sun.tools.javac.code.BoundKind;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.code.Types;
import com.uber.nullaway.Config;
import com.uber.nullaway.handlers.Handler;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import javax.lang.model.type.NullType;
import javax.lang.model.type.TypeKind;
import org.jspecify.annotations.Nullable;

/**
 * Checks nested nullability of the visited LHS type against the RHS argument.
 *
 * <p>Without a recorder, the visitor caches successful wildcard containment checks. Reuse it across
 * checks while the types and their annotations remain unchanged.
 *
 * <p>A visitor with a {@link NullabilityMismatches} recorder serves one root comparison. It
 * continues after a rejection so the diagnostic can name every rejected position. Repeated
 * comparisons link to the first visit's trace. The root result agrees with the ordinary check.
 */
public class CheckIdenticalNullabilityVisitor extends Types.DefaultTypeVisitor<Boolean, Type> {
  @VisibleForTesting static volatile @Nullable Consumer<Type> shapeListener;
  @VisibleForTesting static volatile @Nullable Consumer<Type> concreteListener;

  private final VisitorState state;
  private final GenericsChecks genericsChecks;
  private final Config config;
  private final Handler handler;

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

  /** A class symbol, enclosing type, and all type arguments for a containment check. */
  private record ParameterizationKey(
      Equivalence.Wrapper<Symbol.TypeSymbol> symbol, Object enclosing, List<Object> arguments) {}

  /**
   * An annotated type argument that javac can rebuild during substitution. Its children are
   * interned keys, so hashing a parameterization never recursively walks its shared type graph.
   */
  private record ClassTypeKey(
      ParameterizationKey parameterization, boolean raw, List<Symbol.TypeSymbol> annotations) {}

  /** An array's component key and the annotations on this dimension. */
  private record ArrayTypeKey(Object component, List<Symbol.TypeSymbol> annotations) {}

  /** A wildcard's stated constraint. An implicit upper bound comes from its containing type. */
  private record WildcardTypeKey(
      BoundKind kind, @Nullable Object bound, List<Symbol.TypeSymbol> annotations) {}

  /**
   * A use of a type variable or capture. The variable symbol identifies its declaration or capture
   * conversion. Use-site annotations, attached bounds, and the captured wildcard determine how the
   * use is compared.
   */
  private record TypeVariableKey(
      Equivalence.Wrapper<Symbol.TypeSymbol> declaration,
      Equivalence.Wrapper<Type> upperBound,
      Equivalence.Wrapper<Type> lowerBound,
      @Nullable Object capturedWildcard,
      List<Symbol.TypeSymbol> annotations) {}

  /**
   * Shares comparison nodes within one diagnostic. Interns class, array, wildcard, and type
   * variable uses with matching components and annotations during diagnostic recording. Variable
   * keys retain the symbol and attached bound identities, so separate captures stay distinct.
   * Intersections and other types use object identity.
   */
  private final class RecordingGraph {
    private final Map<ContainmentKey, NullabilityMismatches.WildcardComparison> wildcards =
        new HashMap<>();
    private final Map<WildcardPair, NullabilityMismatches.WildcardComparison> active =
        new HashMap<>();
    private final Map<ConcretePair, CompletedComparison> completed = new HashMap<>();
    private final IdentityHashMap<Type, Object> byIdentity = new IdentityHashMap<>();
    private final Map<Object, Object> keys = new HashMap<>();

    /** Returns the interned key for {@code type}. */
    Object key(@Nullable Type type) {
      if (type == null) {
        return Equivalence.identity().wrap(null);
      }
      Object cached = byIdentity.get(type);
      if (cached != null) {
        return cached;
      }
      Object interned = keys.computeIfAbsent(shape(type), ignored -> new Object());
      byIdentity.put(type, interned);
      return interned;
    }

    /** Returns the components of a recording key, or the type identity for other types. */
    private Object shape(Type type) {
      var listener = shapeListener;
      if (listener != null) {
        listener.accept(type);
      }
      if (type instanceof Type.ClassType classType && !classType.isIntersection()) {
        return new ClassTypeKey(
            parameterizationKey(classType), classType.isRaw(), annotations(classType));
      }
      if (type instanceof Type.ArrayType array) {
        return new ArrayTypeKey(key(array.elemtype), annotations(array));
      }
      if (type instanceof Type.WildcardType wildcard) {
        return new WildcardTypeKey(
            wildcard.kind,
            wildcard.kind == BoundKind.UNBOUND ? null : key(wildcard.type),
            annotations(wildcard));
      }
      if (type instanceof Type.TypeVar variable) {
        return new TypeVariableKey(
            Equivalence.identity().wrap(variable.tsym),
            Equivalence.identity().wrap(variable.getUpperBound()),
            Equivalence.identity().wrap(variable.getLowerBound()),
            variable instanceof Type.CapturedType capture ? key(capture.wildcard) : null,
            annotations(variable));
      }
      return Equivalence.identity().wrap(type);
    }

    /** Returns the declarations of the type-use annotations on one node. */
    private static List<Symbol.TypeSymbol> annotations(Type type) {
      return type.getAnnotationMirrors().stream().map(annotation -> annotation.type.tsym).toList();
    }
  }

  /** The identity guard for recursive bounds whose enclosing captures keep changing. */
  private record WildcardPair(Equivalence.Wrapper<Type> lhs, Equivalence.Wrapper<Type> rhs) {}

  private record ConcretePair(Object lhs, Object rhs) {}

  private record CompletedComparison(
      boolean result, NullabilityMismatches.SharedComparison trace) {}

  private final @Nullable RecordingGraph recordingGraph;

  /** Keys each part of the class parameterization in the current comparison mode. */
  private ParameterizationKey parameterizationKey(Type.ClassType type) {
    return new ParameterizationKey(
        Equivalence.identity().wrap(type.tsym),
        typeKey(type.getEnclosingType()),
        type.getTypeArguments().stream().map(this::typeKey).toList());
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
   * comparison it rejects. A recording visitor serves a single root comparison. Repeated wildcard
   * comparisons link to the first visit, including when that visit is still in progress.
   */
  CheckIdenticalNullabilityVisitor(
      VisitorState state,
      GenericsChecks genericsChecks,
      Config config,
      Handler handler,
      @Nullable NullabilityMismatches mismatches) {
    this.state = state;
    this.genericsChecks = genericsChecks;
    this.config = config;
    this.handler = handler;
    this.mismatches = mismatches;
    this.recordingGraph = mismatches == null ? null : new RecordingGraph();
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
    List<Type> lhsTypeArguments = lhsType.getTypeArguments();
    List<Type> rhsTypeArguments = rhsTypeAsSuper.getTypeArguments();
    // This is impossible, considering the fact that standard Java subtyping succeeds before
    // running NullAway
    if (lhsTypeArguments.size() != rhsTypeArguments.size()) {
      throw new RuntimeException(
          "Number of types arguments in " + rhsTypeAsSuper + " does not match " + lhsType);
    }
    Type.ClassType rhsClassTypeAsSuper = (Type.ClassType) rhsTypeAsSuper;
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
            rhsParameterization)) {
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
    // We use rhsTypeAsSuper here rather than rhsType, since rhsType may be a captured type
    // variable, whose getEnclosingType() returns null.
    NullabilityMismatches.Scope saved =
        mismatches == null ? null : mismatches.enterEnclosingType(lhsType, rhsClassTypeAsSuper);
    try {
      return lhsType.getEnclosingType().accept(this, rhsTypeAsSuper.getEnclosingType())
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
    if (mismatches == null) {
      return lhsType.accept(this, rhsType);
    }
    ConcretePair pair = new ConcretePair(typeKey(lhsType), typeKey(rhsType));
    var completed = castToNonNull(recordingGraph).completed;
    CompletedComparison previous = completed.get(pair);
    if (previous != null) {
      mismatches.reuse(previous.trace());
      return previous.result();
    }
    var listener = concreteListener;
    if (listener != null) {
      listener.accept(lhsType);
    }
    var trace = new NullabilityMismatches.SharedComparison(this::typeKey);
    var saved = mismatches.begin(trace);
    try {
      boolean result = lhsType.accept(this, rhsType);
      completed.put(pair, new CompletedComparison(result, trace));
      return result;
    } finally {
      mismatches.restore(saved);
    }
  }

  /**
   * Handles JLS 4.5.1 type-argument containment for wildcard formal type arguments, using
   * NullAway's nullability-aware subtype relation in place of plain Java subtyping. A formal {@code
   * ? extends S} contains actual arguments whose upper bound is a subtype of {@code S}; a formal
   * {@code ? super S} contains concrete actuals {@code T} and wildcard actuals {@code ? super T}
   * when {@code S <: T}; and a formal {@code ?} is treated as {@code ? extends B}, where {@code B}
   * is the corresponding type variable's upper bound.
   *
   * @param lhsWildcard the formal wildcard type argument on the left
   * @param lhsUpperBound the upper bound of {@code lhsWildcard}
   * @param rhsTypeArgument the actual type argument on the right whose containment is checked
   * @param rhsUpperBound the upper bound of {@code rhsTypeArgument}
   * @param key identifies this comparison: {@code lhsWildcard}, {@code rhsTypeArgument}, their
   *     position, and the parameterized types that contain them, before their bounds are computed
   * @return whether {@code lhsWildcard} contains {@code rhsTypeArgument}. Recursive visits
   *     provisionally return {@code true}. When recording, every repeat returns {@code true} after
   *     linking to the first visit, even if that visit already rejected the comparison.
   */
  private boolean wildcardContains(
      Type.WildcardType lhsWildcard,
      Type lhsUpperBound,
      Type rhsTypeArgument,
      Type rhsUpperBound,
      ContainmentKey key) {
    if (mismatches != null) {
      // One recording covers one root check. A repeat contributes its edge to the graph.
      // The first visit already contributes the result to the root, even if still in progress.
      var graph = castToNonNull(recordingGraph);
      var pair =
          new WildcardPair(
              Equivalence.identity().wrap(lhsWildcard),
              Equivalence.identity().wrap(rhsTypeArgument));
      var previous = graph.active.get(pair);
      if (previous == null) {
        previous = graph.wildcards.get(key);
      }
      if (previous != null) {
        mismatches.reuse(previous);
        return true;
      }
      var trace = new NullabilityMismatches.WildcardComparison(this::typeKey);
      graph.wildcards.put(key, trace);
      graph.active.put(pair, trace);
      var saved = mismatches.begin(trace);
      try {
        return compareBounds(lhsWildcard, lhsUpperBound, rhsTypeArgument, rhsUpperBound);
      } finally {
        mismatches.restore(saved);
        graph.active.remove(pair);
      }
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
      boolean result = compareBounds(lhsWildcard, lhsUpperBound, rhsTypeArgument, rhsUpperBound);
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
    NullabilityMismatches.Scope saved =
        mismatches == null
            ? null
            : mismatches.enterUpperBounds(
                lhsWildcard,
                lhsUpperBound,
                GenericsUtils.asWildcard(rhsTypeArgument) == null ? null : rhsTypeArgument,
                rhsUpperBound);
    try {
      return typeArgumentSubtype(lhsUpperBound, rhsUpperBound);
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
      // Inference can supply a wildcard with no lower bound. We skip that comparison.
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
      return typeArgumentSubtype(rhsBound, lhsBound);
    } finally {
      restore(saved);
    }
  }

  /**
   * Returns whether the actual type argument on the right is a nullability-aware subtype of the
   * formal type argument on the left. This check first rejects flows from nullable to non-null at
   * the top level of the type argument, then compares the nested nullability with {@link
   * #isSubtype}.
   */
  private boolean typeArgumentSubtype(Type lhsType, Type rhsType) {
    boolean isLHSNullableAnnotated = genericsChecks.isNullableAnnotated(lhsType);
    boolean isRHSNullableAnnotated = genericsChecks.isNullableAnnotated(rhsType);
    if (isRHSNullableAnnotated && !isLHSNullableAnnotated) {
      reject(NullabilityMismatches.Relation.SUBTYPE, false, lhsType, rhsType);
      return false;
    }
    return isSubtype(lhsType, rhsType);
  }
}
