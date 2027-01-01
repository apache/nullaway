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
import com.sun.source.tree.ArrayAccessTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.SwitchExpressionTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.tree.JCTree;
import com.uber.nullaway.CodeAnnotationInfo;
import com.uber.nullaway.Config;
import com.uber.nullaway.NullAway;
import com.uber.nullaway.NullabilityUtil;
import com.uber.nullaway.handlers.Handler;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Decides whether the type NullAway computes for a tree is a written type: one that null-marked
 * code spells out, possibly with type arguments substituted that are themselves written. A type
 * variable without an annotation in a written type has the nullness of its declared bound.
 *
 * <p>In any other type the missing annotation has unspecified nullness. javac drops type-use
 * annotations from the types it infers for a call, a {@code var}, an implicitly typed lambda
 * parameter, or a conditional expression, and NullAway does not restore all of them (#1585, #2195);
 * and unmarked code gives an unannotated type no nullness (#2177).
 *
 * <p>The answer describes the origin of a type, not the type, so a caller has to ask about the
 * expression or the parameter that the type was computed for.
 */
class WrittenTypes {
  private final Config config;
  private final Handler handler;

  /**
   * The path to the initializer of each variable of the compilation unit that is declared without a
   * type: {@code var} locals and pattern bindings, and implicitly typed lambda parameters. Empty
   * for a variable without an initializer, which includes the variable of an enhanced {@code for}.
   * {@code null} until the first question about a variable.
   */
  private @Nullable Map<Symbol, Optional<TreePath>> variablesWithoutWrittenType;

  /**
   * Answers for expressions, so that the links of a chain, such as the receivers in {@code
   * a.b(x).c(y)} or a {@code var} initialized with another one, are each examined once.
   */
  private final IdentityHashMap<ExpressionTree, Boolean> writtenExpressions =
      new IdentityHashMap<>();

  WrittenTypes(Config config, Handler handler) {
    this.config = config;
    this.handler = handler;
  }

  /** Forgets the answers for a compilation unit. */
  void clear() {
    variablesWithoutWrittenType = null;
    writtenExpressions.clear();
  }

  /** Returns whether the type of {@code expression} is written. */
  boolean isWritten(ExpressionTree expression, VisitorState state) {
    ExpressionTree stripped = ASTHelpers.stripParentheses(expression);
    Boolean known = writtenExpressions.get(stripped);
    if (known == null) {
      known = computeIsWritten(stripped, state);
      writtenExpressions.put(stripped, known);
    }
    return known;
  }

  /**
   * Computes the answer of {@link #isWritten(ExpressionTree, VisitorState)} for an expression that
   * is not parenthesized.
   */
  boolean computeIsWritten(ExpressionTree expression, VisitorState state) {
    if (expression instanceof IdentifierTree identifier) {
      return !(ASTHelpers.getSymbol(identifier) instanceof Symbol.VarSymbol variable)
          || isWritten(variable, state);
    }
    if (expression instanceof MemberSelectTree memberSelect) {
      return !(ASTHelpers.getSymbol(memberSelect) instanceof Symbol.VarSymbol field)
          || (isMarked(field, state)
              && isReceiverWritten(memberSelect.getExpression(), field, state));
    }
    if (expression instanceof MethodInvocationTree call) {
      Symbol.MethodSymbol method = ASTHelpers.getSymbol(call);
      return !GenericsChecks.isCallNeedingInference(call)
          // the clone of an array has the type of the array
          && (method.owner.equals(state.getSymtab().arrayClass) || isMarked(method, state))
          && isReceiverWritten(call, state);
    }
    if (expression instanceof NewClassTree) {
      return !GenericsChecks.isCallNeedingInference(expression);
    }
    if (expression instanceof ArrayAccessTree arrayAccess) {
      return isWritten(arrayAccess.getExpression(), state);
    }
    if (expression instanceof AssignmentTree assignment) {
      return isWritten(assignment.getVariable(), state);
    }
    return !(expression instanceof ConditionalExpressionTree)
        && !(expression instanceof SwitchExpressionTree);
  }

  /** Returns whether the type arguments that the receiver of {@code call} has are written. */
  private boolean isReceiverWritten(MethodInvocationTree call, VisitorState state) {
    Symbol.MethodSymbol method = ASTHelpers.getSymbol(call);
    ExpressionTree receiver =
        ASTHelpers.stripParentheses(call.getMethodSelect()) instanceof MemberSelectTree select
            ? select.getExpression()
            : null;
    return method.isConstructor()
        ? isEnclosingInstanceWritten(method, receiver, state)
        : isReceiverWritten(receiver, method, state);
  }

  /**
   * Returns whether the type arguments that the enclosing instance has at a constructor call are
   * written. A class that is not an inner member class has no such type arguments, so the result
   * for it is {@code true}.
   *
   * @param outer the enclosing instance, or {@code null} where the call does not name one
   */
  private boolean isEnclosingInstanceWritten(
      Symbol.MethodSymbol constructor, @Nullable ExpressionTree outer, VisitorState state) {
    Symbol constructed = constructor.owner;
    return !(constructed.owner instanceof Symbol.ClassSymbol)
        || isReceiverWritten(outer, constructed, state);
  }

  /**
   * Returns whether the type arguments that the receiver has in the class that declares {@code
   * member} are written: the type of the receiver is, and so are the supertype clauses between the
   * two classes. A static member has no receiver, so the result for it is {@code true}.
   *
   * @param receiver the receiver expression, or {@code null} for a member named without one
   */
  private boolean isReceiverWritten(
      @Nullable ExpressionTree receiver, Symbol member, VisitorState state) {
    if (ASTHelpers.isStatic(member)) {
      return true;
    }
    Type receiverType =
        receiver == null
            ? implicitReceiverType(member, state)
            : castToNonNull(ASTHelpers.getType(receiver));
    return (receiver == null || isWritten(receiver, state))
        && areSupertypeClausesWritten(receiverType, member.owner, state, config, handler);
  }

  /** Returns the type of the innermost enclosing class that has {@code member} as a member. */
  private static Type implicitReceiverType(Symbol member, VisitorState state) {
    for (Tree enclosing : state.getPath()) {
      if (enclosing instanceof ClassTree classTree) {
        Symbol.ClassSymbol classSymbol = ASTHelpers.getSymbol(classTree);
        if (member.isMemberOf(classSymbol, state.getTypes())) {
          return classSymbol.type;
        }
      }
    }
    return member.owner.type; // diff-coverage: ignore -- JLS 15.12.1, 6.5.6.1
  }

  /** Returns whether the type of a variable named without a receiver expression is written. */
  private boolean isWritten(Symbol.VarSymbol variable, VisitorState state) {
    if (variable.getKind().isField()) {
      return isMarked(variable, state) && isReceiverWritten(null, variable, state);
    }
    if (variablesWithoutWrittenType == null) {
      variablesWithoutWrittenType = variablesWithoutWrittenType(state);
    }
    Optional<TreePath> initializer = variablesWithoutWrittenType.get(variable);
    return initializer == null
        || (initializer.isPresent()
            && isWritten(
                (ExpressionTree) initializer.get().getLeaf(), state.withPath(initializer.get())));
  }

  /** Collects {@link #variablesWithoutWrittenType} from the compilation unit. */
  private static Map<Symbol, Optional<TreePath>> variablesWithoutWrittenType(VisitorState state) {
    Map<Symbol, Optional<TreePath>> result = new HashMap<>();
    new TreePathScanner<@Nullable Void, @Nullable Void>() {
      @Override
      public @Nullable Void visitVariable(VariableTree tree, @Nullable Void unused) {
        if (ASTHelpers.hasImplicitType(tree, state)) {
          result.put(
              castToNonNull(ASTHelpers.getSymbol(tree)),
              Optional.ofNullable(tree.getInitializer())
                  .map(initializer -> new TreePath(getCurrentPath(), initializer)));
        }
        return super.visitVariable(tree, null);
      }
    }.scan(new TreePath(state.getPath().getCompilationUnit()), null);
    return result;
  }

  /**
   * Returns whether the type of the formal parameter that receives argument {@code index} is
   * written. A parameter of a call that needs inference has one where it is declared with a class
   * type and inference puts no wildcard into it. Inference replaces only the type variables in
   * {@code Collection<? extends E>}, but the whole of {@code E}; and the wildcard in a {@code Box<?
   * extends Object>} that it finds for {@code E} can be one that nobody wrote.
   *
   * @param call a method or constructor call
   */
  boolean isParameterWritten(ExpressionTree call, int index, VisitorState state) {
    Symbol.MethodSymbol called = castToNonNull((Symbol.MethodSymbol) ASTHelpers.getSymbol(call));
    Symbol.MethodSymbol method =
        call instanceof NewClassTree creation && creation.getClassBody() != null
            ? NullAway.getSymbolOfSuperConstructor(called, state)
            : called;
    // javac passes the enclosing instance of an anonymous subclass of an inner class as the first
    // argument
    if (method.getParameters().size() != called.getParameters().size()) {
      return false;
    }
    if (!isMarked(method, state)
        || !(call instanceof MethodInvocationTree methodCall
            ? isReceiverWritten(methodCall, state)
            : isEnclosingInstanceWritten(
                method, ((NewClassTree) call).getEnclosingExpression(), state))) {
      return false;
    }
    if (!GenericsChecks.isCallNeedingInference(call)) {
      return true;
    }
    Type declaredType = parameterType(method.type, index);
    Type instantiatedType =
        parameterType(
            call instanceof MethodInvocationTree methodCall
                ? castToNonNull(ASTHelpers.getType(methodCall.getMethodSelect()))
                : ((JCTree.JCNewClass) call).constructorType,
            index);
    Symbol diamondClass = call instanceof NewClassTree ? method.owner : null;
    if (hasInferredWildcard(declaredType, instantiatedType, method, diamondClass)) {
      return false;
    }
    while (declaredType instanceof Type.ArrayType arrayType) {
      declaredType = arrayType.getComponentType();
    }
    return declaredType instanceof Type.ClassType;
  }

  /** Returns the type of the parameter that receives argument {@code index}. */
  private static Type parameterType(Type methodType, int index) {
    List<Type> parameterTypes = methodType.getParameterTypes();
    return parameterTypes.get(Math.min(index, parameterTypes.size() - 1));
  }

  /**
   * Returns whether inference replaced a type variable of {@code declared} by a type that contains
   * a wildcard.
   *
   * @param declared a type in the declared signature of {@code method}
   * @param instantiated the type in the same position of the signature at the call
   * @param method the called method or constructor, whose type variables are inferred
   * @param diamondClass the class whose type variables a diamond infers, or {@code null}
   */
  private static boolean hasInferredWildcard(
      Type declared, Type instantiated, Symbol method, @Nullable Symbol diamondClass) {
    if (declared instanceof Type.TypeVar) {
      Symbol owner = declared.tsym.owner;
      return (owner.equals(method) || owner.equals(diamondClass)) && containsWildcard(instantiated);
    }
    List<Type> declaredParts = partsOf(declared);
    List<Type> instantiatedParts = partsOf(instantiated);
    for (int i = 0; i < declaredParts.size(); i++) {
      if (hasInferredWildcard(
          declaredParts.get(i), instantiatedParts.get(i), method, diamondClass)) {
        return true;
      }
    }
    return false;
  }

  /** Returns whether {@code type} is a wildcard or has one in a part of it at any depth. */
  private static boolean containsWildcard(Type type) {
    return type instanceof Type.WildcardType
        || partsOf(type).stream().anyMatch(WrittenTypes::containsWildcard);
  }

  /**
   * Returns the types that {@code type} is composed of: the element type of an array, the bound of
   * a wildcard, the components of an intersection, or the type arguments of a class and of the
   * classes that enclose it. Empty for a type variable.
   */
  private static List<Type> partsOf(Type type) {
    if (type instanceof Type.ArrayType arrayType) {
      return List.of(arrayType.getComponentType());
    }
    if (type instanceof Type.WildcardType wildcard) {
      return List.of(wildcard.type);
    }
    return type instanceof Type.IntersectionClassType intersection
        ? intersection.getExplicitComponents()
        : type.allparams();
  }

  /**
   * Returns whether the parameter and return types of a referenced method are written, viewed as a
   * member of the qualifier of the method reference.
   */
  boolean isReferencedMethodWritten(MemberReferenceTree reference, VisitorState state) {
    Symbol.MethodSymbol method = castToNonNull(ASTHelpers.getSymbol(reference));
    return isMarked(method, state)
        && isReceiverWritten(reference.getQualifierExpression(), method, state);
  }

  /**
   * Returns whether the supertype clauses between {@code targetType} and the interface that
   * declares the method {@code function} implements are written.
   *
   * @param function a lambda or a method reference
   */
  boolean isInterfaceMethodWritten(ExpressionTree function, Type targetType, VisitorState state) {
    return areSupertypeClausesWritten(
        targetType,
        NullabilityUtil.getFunctionalInterfaceMethod(function, state.getTypes()).owner,
        state,
        config,
        handler);
  }

  /**
   * Returns whether the target type of a conditional expression or a lambda is written: the type of
   * the variable it is assigned to, the parameter it is passed for, or the return type of the
   * enclosing method.
   *
   * @param path the path to the conditional expression or the lambda
   */
  boolean isTargetWritten(TreePath path, VisitorState state) {
    Tree child = path.getLeaf();
    TreePath parentPath = path.getParentPath();
    while (parentPath.getLeaf() instanceof ParenthesizedTree
        || parentPath.getLeaf() instanceof ConditionalExpressionTree) {
      child = parentPath.getLeaf();
      parentPath = parentPath.getParentPath();
    }
    Tree parent = parentPath.getLeaf();
    if (parent instanceof AssignmentTree assignment) {
      return isWritten(assignment.getVariable(), state);
    }
    List<? extends ExpressionTree> arguments =
        parent instanceof MethodInvocationTree call
            ? call.getArguments()
            : parent instanceof NewClassTree newClass ? newClass.getArguments() : List.of();
    int index = arguments.indexOf(child);
    return index < 0 || isParameterWritten((ExpressionTree) parent, index, state);
  }

  /**
   * Returns whether {@code type}, viewed as {@code supertype}, gets its type arguments from
   * null-marked code: a chain of {@code extends} and {@code implements} clauses leads from the one
   * to the other, and null-marked classes alone write the clauses.
   *
   * @param type a type that has {@code supertype} as a supertype
   */
  static boolean areSupertypeClausesWritten(
      Type type, Symbol supertype, VisitorState state, Config config, Handler handler) {
    Set<Symbol> visited = new HashSet<>();
    Deque<Type> toVisit = new ArrayDeque<>();
    toVisit.add(type);
    while (!toVisit.isEmpty()) {
      Type current = toVisit.remove();
      if (current.tsym.equals(supertype)) {
        return true;
      }
      // the bounds of a type variable and the components of an intersection are no such clauses
      boolean hasClauses = current.tsym instanceof Symbol.ClassSymbol && !current.isCompound();
      if (visited.add(current.tsym)
          && (!hasClauses || isMarked(current.tsym, state, config, handler))) {
        toVisit.addAll(state.getTypes().directSupertypes(current));
      }
    }
    return false;
  }

  private boolean isMarked(Symbol symbol, VisitorState state) {
    return isMarked(symbol, state, config, handler);
  }

  /** Returns whether {@code symbol} is declared in null-marked code. */
  private static boolean isMarked(
      Symbol symbol, VisitorState state, Config config, Handler handler) {
    return !CodeAnnotationInfo.instance(state.context).isSymbolUnannotated(symbol, config, handler);
  }
}
