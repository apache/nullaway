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

import com.google.errorprone.VisitorState;
import com.google.errorprone.util.ASTHelpers;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreePath;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.tree.JCTree;
import com.uber.nullaway.Config;
import com.uber.nullaway.handlers.Handler;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import javax.lang.model.type.TypeKind;
import org.jspecify.annotations.Nullable;

/**
 * Decides whether an {@code Iterable} expression holds no null although its type is an {@code
 * Iterable<T>} whose {@code T} admits null.
 *
 * <p>That holds for {@code List.of(t)}: the {@code E} of {@code List.of} excludes null, so the
 * elements do too, whatever type argument inference gives {@code E}. The type {@code List<T>} does
 * not record it, so the answer comes from the expression: a call that infers its type arguments,
 * the calls chained to it, or a local variable declared with {@code var}, initialized with such an
 * expression, and never assigned again. Any other expression, and a call with an argument that can
 * hold null where its parameter type excludes it, such as a {@code List<T>} passed for a {@code
 * List<E>}, gives no answer.
 *
 * <p>A value of type {@code T} passed where {@code E} excludes null is not taken into account, and
 * neither is any later call on a local variable, such as {@code list.add(t)}: NullAway does not
 * report them (#2196).
 */
final class NonNullElements {

  private final Config config;
  private final Handler handler;

  /** The declaration path of each local variable declared with {@code var}. */
  private final Map<Symbol, TreePath> varLocalDeclarations;

  /** Results of {@link #typeBeforeInference} for calls, by the identity of their trees. */
  private final IdentityHashMap<ExpressionTree, Optional<Type>> typesOfCalls =
      new IdentityHashMap<>();

  NonNullElements(Config config, Handler handler, Map<Symbol, TreePath> varLocalDeclarations) {
    this.config = config;
    this.handler = handler;
    this.varLocalDeclarations = varLocalDeclarations;
  }

  /** Forgets the results for the compilation unit. */
  void clear() {
    typesOfCalls.clear(); // mutant: equivalent VoidMethodCallMutator -- frees memory only
  }

  /** Returns whether {@code iterable} is known to hold no null. */
  boolean excludeNull(ExpressionTree iterable, VisitorState state) {
    return typeArgumentExcludesNull(
        iterable, (Symbol.ClassSymbol) state.getSymtab().iterableType.tsym, 0, state);
  }

  /**
   * Returns whether the type argument of {@code expression}, seen as a {@code superclass}, is a
   * type variable of a call in {@code expression} whose bound excludes null.
   */
  private boolean typeArgumentExcludesNull(
      ExpressionTree expression, Symbol.ClassSymbol superclass, int index, VisitorState state) {
    Type type = typeBeforeInference(expression, state);
    Type typeArgument = type == null ? null : typeArgument(type, superclass, index, state);
    return typeArgument != null
        && GenericsUtils.effectiveWildcardUpperBound(typeArgument, state, config, handler)
            instanceof Type.TypeVar typeVariable
        && !GenericsUtils.isAnnotatedAsNullable(typeVariable, config)
        && !GenericsUtils.upperBoundIsNullable(typeVariable.asElement(), config, handler, state);
  }

  /** Returns a type argument of {@code type} seen as a {@code superclass}, if it has one. */
  private @Nullable Type typeArgument(
      Type type, Symbol.ClassSymbol superclass, int index, VisitorState state) {
    Type asSuper = TypeSubstitutionUtils.asSuper(state.getTypes(), type, superclass, config);
    if (asSuper == null) {
      return null;
    }
    // no raw type is known to get here, since a raw argument makes the result of its call raw
    return asSuper.isRaw() // diff-coverage: ignore -- defensive, see above
        ? null // diff-coverage: ignore -- defensive, see above
        : asSuper.getTypeArguments().get(index);
  }

  /**
   * Returns the type of {@code expression} with the type variables of the calls in it in place of
   * the type arguments inferred for them, such as {@code List<E>} for {@code List.of(t)}. Returns
   * {@code null} for an expression that is no such call, for a call whose arguments can hide a null
   * in the result, and for a {@code null} expression, which stands for a missing receiver or
   * initializer.
   */
  private @Nullable Type typeBeforeInference(
      @Nullable ExpressionTree expression, VisitorState state) {
    // null is no instance of the trees that the rest of the method handles, so it returns null too
    if (expression // mutant: equivalent RemoveConditionalMutator_EQUAL_ELSE -- see above
        == null) {
      return null;
    }
    expression = ASTHelpers.stripParentheses(expression);
    if (expression instanceof IdentifierTree identifier) {
      return typeOfVarLocal(ASTHelpers.getSymbol(identifier), state);
    }
    if (!(expression instanceof NewClassTree) && !(expression instanceof MethodInvocationTree)) {
      return null;
    }
    // a call is an argument once for each type variable of the enclosing call
    Optional<Type> type = typesOfCalls.get(expression);
    if (type == null) {
      type = Optional.ofNullable(typeOfCallBeforeInference(expression, state));
      typesOfCalls.put(expression, type);
    }
    return type.orElse(null);
  }

  /** Computes the result of {@link #typeBeforeInference} for a method or constructor call. */
  private @Nullable Type typeOfCallBeforeInference(ExpressionTree call, VisitorState state) {
    if (call instanceof NewClassTree newClass) {
      Symbol.MethodSymbol constructor = ASTHelpers.getSymbol(newClass);
      return GenericsChecks.isCallNeedingInference(newClass)
              && hidesNoNull(
                  constructor.owner.type,
                  constructor,
                  newClass.getArguments(),
                  ((JCTree.JCNewClass) newClass).varargsElement,
                  state)
          ? constructor.owner.type
          : null;
    }
    MethodInvocationTree invocation = (MethodInvocationTree) call;
    if (!invocation.getTypeArguments().isEmpty()) {
      return null;
    }
    Symbol.MethodSymbol method = ASTHelpers.getSymbol(invocation);
    if (!hidesNoNull(
        method.getReturnType(),
        method,
        invocation.getArguments(),
        ((JCTree.JCMethodInvocation) invocation).varargsElement,
        state)) {
      return null;
    }
    Type receiverType = typeBeforeInference(ASTHelpers.getReceiver(invocation), state);
    // the type of id(box) is the E of id, which says nothing about the type arguments of box
    if (receiverType != null && state.getTypes().asSuper(receiverType, method.owner) != null) {
      return TypeSubstitutionUtils.memberType(
              state.getTypes(), state.getTypes().capture(receiverType), method, config)
          .getReturnType();
    }
    return mentionsAny(method.getReturnType(), method.owner.type.allparams())
        ? null
        : method.getReturnType();
  }

  /** Returns {@link #typeBeforeInference} for the initializer of {@code symbol}. */
  private @Nullable Type typeOfVarLocal(@Nullable Symbol symbol, VisitorState state) {
    TreePath declaration = varLocalDeclarations.get(symbol);
    if (declaration == null || !ASTHelpers.isConsideredFinal(symbol)) {
      return null;
    }
    return typeBeforeInference(((VariableTree) declaration.getLeaf()).getInitializer(), state);
  }

  /**
   * Returns whether no argument of a call can hold null where the parameter type excludes it, for
   * the type variables of the method and its class that {@code resultType} mentions.
   *
   * <p>A value passed for a parameter of type {@code E} does not count. An argument for a parameter
   * that nests {@code E} can hold null unnoticed (#2196), except where {@link
   * #argumentExcludesNull} holds.
   */
  private boolean hidesNoNull(
      Type resultType,
      Symbol.MethodSymbol method,
      List<? extends ExpressionTree> arguments,
      @Nullable Type varargsElement,
      VisitorState state) {
    List<Type> typeVariables = new ArrayList<>(method.type.getTypeArguments());
    typeVariables.addAll(method.owner.type.allparams());
    List<Type> parameterTypes = method.type.getParameterTypes();
    int last = parameterTypes.size() - 1;
    for (Type typeVariable : typeVariables) {
      // the receiver, and not this call, determines a type variable of the class of a method
      boolean inferredHere = method.isConstructor() || typeVariable.tsym.owner.equals(method);
      if (!mentionsAny(resultType, List.of(typeVariable))) {
        continue;
      }
      for (int i = 0; i < arguments.size(); i++) {
        Type parameterType = parameterTypes.get(Math.min(i, last));
        if (i >= last && varargsElement != null) {
          parameterType = ((Type.ArrayType) parameterType).getComponentType();
        }
        if (!parameterType.tsym.equals(typeVariable.tsym)
            && mentionsAny(parameterType, List.of(typeVariable))
            && !argumentExcludesNull(
                arguments.get(i), parameterType, typeVariable, inferredHere, state)) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * Returns whether {@code argument} supplies no null for {@code typeVariable}, which {@code
   * parameterType} nests. That is known only where each type argument that mentions the variable is
   * {@code ? super E} or {@code ? extends E}.
   */
  private boolean argumentExcludesNull(
      ExpressionTree argument,
      Type parameterType,
      Type typeVariable,
      boolean inferredHere,
      VisitorState state) {
    if (!(parameterType instanceof Type.ClassType)) {
      return false;
    }
    Symbol.ClassSymbol parameterClass = (Symbol.ClassSymbol) parameterType.tsym;
    List<Type> typeArguments = parameterType.getTypeArguments();
    for (int i = 0; i < typeArguments.size(); i++) {
      if (!mentionsAny(typeArguments.get(i), List.of(typeVariable))) {
        continue;
      }
      if (!(typeArguments.get(i) instanceof Type.WildcardType wildcard)
          || !wildcard.type.tsym.equals(typeVariable.tsym)
          || (wildcard.isExtendsBound()
              && (GenericsUtils.isAnnotatedAsNullable(wildcard.type, config)
                  || !typeArgumentSuppliesNoNull(
                      argument, parameterClass, i, inferredHere, state)))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Returns whether the type argument of {@code argument}, seen as the class of its parameter type,
   * supplies no null for {@code ? extends E}. Where the call infers {@code E}, inference fails, and
   * is reported, for a type argument that is a type variable that admits null, but not where a
   * wildcard or a nested call hides that type variable (#2189, #1947). The type of a lambda or a
   * method reference does not tell whether it returns null.
   */
  private boolean typeArgumentSuppliesNoNull(
      ExpressionTree argument,
      Symbol.ClassSymbol parameterClass,
      int index,
      boolean inferredHere,
      VisitorState state) {
    argument = ASTHelpers.stripParentheses(argument);
    if (argument instanceof ConditionalExpressionTree conditional) {
      return Stream.of(conditional.getTrueExpression(), conditional.getFalseExpression())
          .allMatch(branch ->
              typeArgumentSuppliesNoNull(branch, parameterClass, index, inferredHere, state));
    }
    if (argument instanceof LambdaExpressionTree || argument instanceof MemberReferenceTree) {
      return false;
    }
    if (GenericsChecks.isCallNeedingInference(argument)) {
      return typeArgumentExcludesNull(argument, parameterClass, index, state);
    }
    Type argumentType = castToNonNull(ASTHelpers.getType(argument));
    if (argumentType.getKind() == TypeKind.NULL) {
      return true;
    }
    Type typeArgument = typeArgument(argumentType, parameterClass, index, state);
    if (typeArgument == null) { // diff-coverage: ignore -- defensive, as for a raw type
      return false; // diff-coverage: ignore -- as above
    }
    Type bound = GenericsUtils.effectiveWildcardUpperBound(typeArgument, state, config, handler);
    if (GenericsUtils.isAnnotatedAsNullable(bound, config)) {
      return false;
    }
    return !GenericsUtils.hasParametricNullness(bound, config, handler, state)
        || (inferredHere
            && config.warnOnGenericInferenceFailure()
            && GenericsUtils.asWildcard(typeArgument) == null);
  }

  /**
   * Returns whether {@code type} mentions one of {@code typeVariables}, in the bound of another
   * type variable as well.
   */
  private static boolean mentionsAny(Type type, List<Type> typeVariables) {
    TypeVarWithSymbolCollector collector =
        new TypeVarWithSymbolCollector(
            symbol -> typeVariables.stream().anyMatch(variable -> variable.tsym.equals(symbol)));
    type.accept(collector, null);
    return !collector.getMatches().isEmpty();
  }
}
