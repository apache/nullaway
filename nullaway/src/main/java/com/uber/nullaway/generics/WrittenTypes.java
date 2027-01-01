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
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.tools.javac.code.BoundKind;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.tree.JCTree;
import com.uber.nullaway.CodeAnnotationInfo;
import com.uber.nullaway.Config;
import com.uber.nullaway.NullAway;
import com.uber.nullaway.NullabilityUtil;
import com.uber.nullaway.handlers.Handler;
import java.util.HashMap;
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
 * <p>Each question is answered with {@code true} only for the trees whose type is known to be
 * written, and with {@code false} for any other tree. A wrong {@code false} loses a report, and a
 * wrong {@code true} rejects valid code. A member of an inner class of a generic class has no
 * written type, because the name {@code Inner} spells no type argument for {@code Outer<T>}.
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

  /** The answers of {@link #computeWrittenSupertypes}, by the symbol of the type. */
  private final Map<Symbol, Set<Symbol>> writtenSupertypes = new HashMap<>();

  WrittenTypes(Config config, Handler handler) {
    this.config = config;
    this.handler = handler;
  }

  /** Forgets the answers for a compilation unit. */
  void clear() {
    variablesWithoutWrittenType = null;
    writtenExpressions.clear();
    writtenSupertypes.clear();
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
    if (expression instanceof IdentifierTree || expression instanceof MemberSelectTree) {
      Symbol symbol = ASTHelpers.getSymbol(expression);
      if (symbol instanceof Symbol.VarSymbol variable) {
        return isWritten(
            variable,
            expression instanceof MemberSelectTree select ? select.getExpression() : null,
            state);
      }
      // the qualifier of a method reference; inference finds the type arguments of a generic class
      return symbol instanceof Symbol.ClassSymbol && symbol.type.getTypeArguments().isEmpty();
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
    return expression instanceof TypeCastTree || expression instanceof ParameterizedTypeTree;
  }

  /** Returns whether the type arguments that the receiver of {@code call} has are written. */
  private boolean isReceiverWritten(MethodInvocationTree call, VisitorState state) {
    Symbol.MethodSymbol method = ASTHelpers.getSymbol(call);
    if (method.isConstructor()) {
      return areSupertypeClausesWritten(method.owner.type, method.owner, state);
    }
    return isReceiverWritten(
        ASTHelpers.stripParentheses(call.getMethodSelect()) instanceof MemberSelectTree select
            ? select.getExpression()
            : null,
        method,
        state);
  }

  /**
   * Returns whether the type arguments that the receiver has in the class that declares {@code
   * member} are written: the type of the receiver is, no type argument takes its bound from another
   * one, and so are the supertype clauses between the two classes. A static member has no receiver,
   * so the result for it is {@code true}.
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
        && !hasImplicitDependentBound(receiverType)
        && areSupertypeClausesWritten(receiverType, member.owner, state);
  }

  /**
   * Returns whether {@code type} has a {@code ?} or a {@code ? super S} as the argument of a type
   * parameter whose bound names another one, as {@code Dependent<@NonNull T, ?>} has for {@code
   * Dependent<A, B extends A>}. javac can drop the annotations of the other arguments from the
   * bound of its capture.
   */
  private static boolean hasImplicitDependentBound(Type type) {
    List<Type> parameters = type.tsym.type.getTypeArguments();
    for (int i = 0; i < type.getTypeArguments().size(); i++) {
      Type.WildcardType wildcard = GenericsUtils.asWildcard(type.getTypeArguments().get(i));
      if (wildcard != null
          && wildcard.kind != BoundKind.EXTENDS
          && parameters.get(i).getUpperBound().containsAny(type.tsym.type.getTypeArguments())) {
        return true;
      }
    }
    return false;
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
    return member.owner.type; // diff-coverage: ignore -- a simple name has such a class
  }

  /**
   * Returns whether the type of {@code variable} is written.
   *
   * @param receiver the receiver expression, or {@code null} for a variable named without one
   */
  private boolean isWritten(
      Symbol.VarSymbol variable, @Nullable ExpressionTree receiver, VisitorState state) {
    boolean isField = variable.getKind().isField();
    if (!isMarked(isField ? variable : variable.owner, state)) {
      return false;
    }
    if (isField) {
      if (variable.name.contentEquals("this")) {
        return true;
      }
      if (variable.name.contentEquals("super")) {
        // the type of super in an anonymous class lacks the annotations of its type arguments
        return !variable.owner.name.isEmpty();
      }
      return isReceiverWritten(receiver, variable, state);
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
   * type and inference replaces each type variable in it by a type without type arguments that is
   * no capture. A {@code Box<T>} or a capture of {@code ? extends T} that inference finds for
   * {@code E} can have lost a {@code @NonNull} that code wrote.
   *
   * @param call a method or constructor call
   */
  boolean isParameterWritten(ExpressionTree call, int index, VisitorState state) {
    Symbol.MethodSymbol called = castToNonNull((Symbol.MethodSymbol) ASTHelpers.getSymbol(call));
    Symbol.MethodSymbol method =
        call instanceof NewClassTree creation && creation.getClassBody() != null
            ? NullAway.getSymbolOfSuperConstructor(called, state)
            : called;
    if (!isMarked(method, state)
        || !(call instanceof MethodInvocationTree methodCall
            ? isReceiverWritten(methodCall, state)
            : areSupertypeClausesWritten(method.owner.type, method.owner, state))) {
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
    // javac passes the enclosing instance that an anonymous class names as the first argument
    if (method.getParameters().size() != called.getParameters().size()
        || countParts(instantiatedType) != countParts(declaredType)) {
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
   * Counts the types that {@code type} is composed of, at any depth, and {@code type} itself. A
   * capture is composed of the wildcard it captures.
   */
  private static int countParts(Type type) {
    List<Type> parts =
        type instanceof Type.ArrayType arrayType
            ? List.of(arrayType.getComponentType())
            : type instanceof Type.WildcardType wildcard
                ? List.of(wildcard.type)
                : type instanceof Type.IntersectionClassType intersection
                    ? intersection.getExplicitComponents()
                    : type instanceof Type.CapturedType captured
                        ? List.of(captured.wildcard)
                        : type.allparams();
    return 1 + parts.stream().mapToInt(WrittenTypes::countParts).sum();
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
        state);
  }

  /**
   * Returns whether the target type of a conditional expression or a lambda is written. Only the
   * type of a variable, of a parameter, or of the result of a method can be, also for a branch of
   * another conditional expression; the result of a lambda or of a {@code switch} has none.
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
    if (parent instanceof VariableTree) {
      return true;
    }
    if (parent instanceof ReturnTree) {
      return castToNonNull(NullabilityUtil.findEnclosingMethodOrLambdaOrInitializer(parentPath))
              .getLeaf()
          instanceof MethodTree;
    }
    if (parent instanceof AssignmentTree assignment) {
      return isWritten(assignment.getVariable(), state);
    }
    List<? extends ExpressionTree> arguments =
        parent instanceof MethodInvocationTree call
            ? call.getArguments()
            : parent instanceof NewClassTree newClass ? newClass.getArguments() : List.of();
    int index = arguments.indexOf(child);
    return index >= 0 && isParameterWritten((ExpressionTree) parent, index, state);
  }

  /**
   * Returns whether {@code type}, viewed as {@code supertype}, gets its type arguments from
   * null-marked code: a chain of {@code extends} and {@code implements} clauses leads from the one
   * to the other, null-marked classes alone write the clauses, and no class in the chain is an
   * inner class of a generic one or an anonymous class, whose clause inference can write. Where
   * several chains lead to {@code supertype}, the one that javac finds first decides.
   *
   * @param type a type that has {@code supertype} as a supertype
   */
  boolean areSupertypeClausesWritten(Type type, Symbol supertype, VisitorState state) {
    if (isInnerClassOfGenericClass(supertype)) {
      return false;
    }
    if (type.tsym.equals(supertype)) {
      return true;
    }
    return writtenSupertypes
        .computeIfAbsent(type.tsym, unused -> computeWrittenSupertypes(type, state))
        .contains(supertype);
  }

  /** Computes the supertypes of {@code type} that it has through clauses of null-marked classes. */
  Set<Symbol> computeWrittenSupertypes(Type type, VisitorState state) {
    Map<Symbol, Boolean> found = new HashMap<>();
    findSupertypes(type, true, found, state);
    found.values().removeIf(isWritten -> !isWritten);
    return found.keySet();
  }

  /**
   * Visits {@code type} and its supertypes in the order in which javac looks for a supertype, and
   * records in {@code found} whether the clauses that first lead to each of them are written.
   */
  private void findSupertypes(
      Type type, boolean isWritten, Map<Symbol, Boolean> found, VisitorState state) {
    if (found.putIfAbsent(type.tsym, isWritten) != null) {
      return;
    }
    // the bounds of a type variable and the components of an intersection are no such clauses
    boolean hasClauses = type.tsym instanceof Symbol.ClassSymbol && !type.isCompound();
    boolean areClausesWritten =
        !hasClauses
            || (isMarked(type.tsym, state)
                && !isInnerClassOfGenericClass(type.tsym)
                && !type.tsym.name.isEmpty());
    for (Type supertype : state.getTypes().directSupertypes(type)) {
      findSupertypes(supertype, isWritten && areClausesWritten, found, state);
    }
  }

  /**
   * Returns whether {@code symbol} is an inner member class whose enclosing type has type
   * arguments. A local or an anonymous class is no member class.
   */
  private static boolean isInnerClassOfGenericClass(Symbol symbol) {
    return symbol.owner instanceof Symbol.ClassSymbol
        && symbol.type instanceof Type.ClassType type
        && !type.getEnclosingType().allparams().isEmpty();
  }

  /** Returns whether {@code symbol} is declared in null-marked code. */
  private boolean isMarked(Symbol symbol, VisitorState state) {
    return !CodeAnnotationInfo.instance(state.context).isSymbolUnannotated(symbol, config, handler);
  }
}
