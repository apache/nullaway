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
import com.sun.source.util.TreeScanner;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.tree.JCTree;
import com.uber.nullaway.CodeAnnotationInfo;
import com.uber.nullaway.Config;
import com.uber.nullaway.handlers.Handler;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
   * The initializer of each variable of the compilation unit that is declared without a type:
   * {@code var} locals and pattern bindings, and implicitly typed lambda parameters. Empty for a
   * variable without an initializer, which includes the variable of an enhanced {@code for}. {@code
   * null} until the first question about a variable.
   */
  private @Nullable Map<Symbol, Optional<ExpressionTree>> variablesWithoutWrittenType;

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
          || (isWritten(field, state)
              && (field.isStatic() || isWritten(memberSelect.getExpression(), state)));
    }
    if (expression instanceof MethodInvocationTree call) {
      return !GenericsChecks.isCallNeedingInference(call)
          && isMarked(ASTHelpers.getSymbol(call), state)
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

  /** Returns whether {@code call} has no receiver expression, or one whose type is written. */
  private boolean isReceiverWritten(MethodInvocationTree call, VisitorState state) {
    return ASTHelpers.getSymbol(call).isStatic()
        || !(ASTHelpers.stripParentheses(call.getMethodSelect()) instanceof MemberSelectTree select)
        || isWritten(select.getExpression(), state);
  }

  /** Returns whether the type of a variable, viewed inside its own class, is written. */
  boolean isWritten(Symbol.VarSymbol variable, VisitorState state) {
    if (variable.getKind().isField()) {
      return isMarked(variable, state);
    }
    if (variablesWithoutWrittenType == null) {
      variablesWithoutWrittenType = variablesWithoutWrittenType(state);
    }
    Optional<ExpressionTree> initializer = variablesWithoutWrittenType.get(variable);
    return initializer == null || (initializer.isPresent() && isWritten(initializer.get(), state));
  }

  /** Collects {@link #variablesWithoutWrittenType} from the compilation unit. */
  private static Map<Symbol, Optional<ExpressionTree>> variablesWithoutWrittenType(
      VisitorState state) {
    Map<Symbol, Optional<ExpressionTree>> result = new HashMap<>();
    new TreeScanner<@Nullable Void, @Nullable Void>() {
      @Override
      public @Nullable Void visitVariable(VariableTree tree, @Nullable Void unused) {
        if (ASTHelpers.hasImplicitType(tree, state)) {
          result.put(
              castToNonNull(ASTHelpers.getSymbol(tree)),
              Optional.ofNullable(tree.getInitializer()));
        }
        return super.visitVariable(tree, null);
      }
    }.scan(state.getPath().getCompilationUnit(), null);
    return result;
  }

  /**
   * Returns whether the type of the formal parameter that receives argument {@code index} is
   * written. A parameter of a call that needs inference has one where it is declared with a class
   * type: inference replaces only the type variables in {@code Collection<? extends E>}, but the
   * whole of {@code E}.
   *
   * @param call a method or constructor call
   */
  boolean isParameterWritten(ExpressionTree call, int index, VisitorState state) {
    Symbol.MethodSymbol method = castToNonNull((Symbol.MethodSymbol) ASTHelpers.getSymbol(call));
    if (!isMarked(method, state)
        || (call instanceof MethodInvocationTree methodCall
            && !isReceiverWritten(methodCall, state))) {
      return false;
    }
    if (!GenericsChecks.isCallNeedingInference(call)) {
      return true;
    }
    List<Symbol.VarSymbol> parameters = method.getParameters();
    Type parameterType = parameters.get(Math.min(index, parameters.size() - 1)).type;
    while (parameterType instanceof Type.ArrayType arrayType) {
      parameterType = arrayType.getComponentType();
    }
    return parameterType instanceof Type.ClassType;
  }

  /**
   * Returns whether the parameter and return types of a referenced method are written, viewed as a
   * member of the qualifier of the method reference.
   */
  boolean isReferencedMethodWritten(MemberReferenceTree reference, VisitorState state) {
    return isMarked(castToNonNull(ASTHelpers.getSymbol(reference)), state)
        && isWritten(reference.getQualifierExpression(), state);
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
    if (parent instanceof VariableTree variable) {
      return !((JCTree.JCVariableDecl) variable).declaredUsingVar();
    }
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
   * Returns whether {@code type}, viewed as the class of {@code supertype}, gets its type arguments
   * from null-marked code alone: each class between the two that names the next one in an {@code
   * extends} or {@code implements} clause is null-marked.
   */
  boolean areSupertypeClausesWritten(Type type, Type supertype, VisitorState state) {
    if (type.tsym.equals(supertype.tsym) || !(supertype.tsym instanceof Symbol.ClassSymbol)) {
      return true;
    }
    for (Type between : state.getTypes().closure(type)) {
      if (!between.tsym.equals(supertype.tsym)
          && between.tsym.isSubClass(supertype.tsym, state.getTypes())
          && !isMarked(between.tsym, state)) {
        return false;
      }
    }
    return true;
  }

  /** Returns whether {@code symbol} is declared in null-marked code. */
  private boolean isMarked(Symbol symbol, VisitorState state) {
    return !CodeAnnotationInfo.instance(state.context).isSymbolUnannotated(symbol, config, handler);
  }
}
