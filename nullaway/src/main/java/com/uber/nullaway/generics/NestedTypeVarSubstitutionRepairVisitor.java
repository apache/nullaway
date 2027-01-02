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

import static com.uber.nullaway.NullabilityUtil.pathWithLeaf;

import com.google.errorprone.VisitorState;
import com.google.errorprone.util.ASTHelpers;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.util.TreePath;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.code.Types;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.util.ListBuffer;
import com.uber.nullaway.Config;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntFunction;
import org.jspecify.annotations.Nullable;

/**
 * Repairs inferred substitutions for method type variables in a call-site type using nested
 * nullability annotations from the corresponding actual argument type, which for a method reference
 * is the type its functional interface method gives that argument.
 */
final class NestedTypeVarSubstitutionRepairVisitor
    extends Types.DefaultTypeVisitor<Type, NestedTypeVarSubstitutionRepairVisitor.RepairContext> {

  /** declared method type for generic method */
  private final Type.MethodType origMethodType;

  /** method type inferred by javac at the call site or at the method reference */
  private final Type.MethodType methodTypeAtCallSite;

  /** symbol of the invoked or referenced generic method */
  private final Symbol.MethodSymbol methodSymbol;

  private final VisitorState state;
  private final Config config;

  /**
   * use this map to store repaired substitutions for method type variables, to ensure we use the
   * same nested annotations for all occurrences of the same type variable
   */
  private final Map<Symbol.TypeVariableSymbol, Type> repairedSubstitutions = new HashMap<>();

  /**
   * Whether the result keeps nested types that javac inferred, and that can lack nullness
   * annotations, for a type variable of the method
   */
  private boolean lacksNestedAnnotations;

  /**
   * Repairs nested nullability annotations in the inferred call-site method type for a generic
   * method invocation. In narrow cases, javac drops or misplaces nested type-use nullability
   * annotations on type variables in its inferred type for a generic method at a call site. See <a
   * href="https://github.com/uber/NullAway/issues/1455">issue 1455</a>. This method repairs those
   * annotations based on the types of actual parameters. It does not attempt to be a very general
   * fix, as we do not fully understand the scenarios where this can arise.
   *
   * @param genericsChecks the owning generics checker, used to compute actual argument types
   * @param invocationTree the method invocation tree for the generic method call
   * @param origMethodType the declared method type for the generic method
   * @param methodTypeAtCallSite the method type inferred by javac at the call site
   * @param invocationPath the path to the invocation tree, or null if not available
   * @param state the visitor state
   * @param config the NullAway configuration
   * @param calledFromDataflow true if the repair is being computed as part of dataflow analysis
   * @return a method type based on {@code methodTypeAtCallSite}, with nested nullability
   *     annotations on method type-variable substitutions restored where possible
   */
  static Type.MethodType repairMethodType(
      GenericsChecks genericsChecks,
      MethodInvocationTree invocationTree,
      Type.MethodType origMethodType,
      Type.MethodType methodTypeAtCallSite,
      @Nullable TreePath invocationPath,
      VisitorState state,
      Config config,
      boolean calledFromDataflow) {
    Symbol.MethodSymbol methodSymbol = ASTHelpers.getSymbol(invocationTree);
    if (methodSymbol.isVarArgs()) {
      // skip handling of varargs for now
      return methodTypeAtCallSite;
    }
    VisitorState invocationState =
        state.withPath(
            pathWithLeaf(
                invocationPath != null ? invocationPath : state.getPath(), invocationTree));
    List<? extends ExpressionTree> actualParams = invocationTree.getArguments();
    // IMPORTANT: the actual argument type is the result of getTreeType(), which will apply
    // NullAway's own reasoning about nullability of nested types, e.g., by running generic method
    // inference at nested levels of the expression.  This is how the actual argument type ends up
    // having the "ground truth" information about nullability of nested types, which is used to
    // repair the javac-determined call site type.
    return new NestedTypeVarSubstitutionRepairVisitor(
            methodSymbol, origMethodType, methodTypeAtCallSite, invocationState, config)
        .repairParameterTypes(i -> {
          ExpressionTree actualParam = actualParams.get(i);
          return genericsChecks.getTreeType(
              actualParam,
              invocationState.withPath(pathWithLeaf(invocationState.getPath(), actualParam)),
              calledFromDataflow);
        });
  }

  /**
   * Repairs nested nullability annotations in the type javac inferred for a generic method at a
   * reference to it, based on the parameter types of the functional interface method, which are the
   * types of the arguments the referenced method receives. A type variable of the method that
   * occurs in no parameter takes the annotations of the functional interface method's return type.
   * Each type variable takes one set of nested annotations for all its occurrences, so a functional
   * interface method whose own types disagree on them stays incompatible with the result.
   *
   * @param methodReference the reference to the generic method
   * @param origMethodType the declared method type for the generic method
   * @param referentType the method type javac inferred at the reference, with as many parameters as
   *     {@code origMethodType}
   * @param functionalInterfaceMethodType the type of the functional interface method as a member of
   *     the target type of the reference
   * @param state the visitor state
   * @param config the NullAway configuration
   * @return a method type based on {@code referentType}, with nested nullability annotations on
   *     method type-variable substitutions restored, or {@code null} where they cannot be restored
   *     for an occurrence of a type variable, such as one inferred as the least upper bound of
   *     {@code ArrayList<@Nullable T>} and {@code LinkedList<@Nullable T>}
   */
  static Type.@Nullable MethodType repairReferentType(
      JCTree.JCMemberReference methodReference,
      Type.MethodType origMethodType,
      Type.MethodType referentType,
      Type.MethodType functionalInterfaceMethodType,
      VisitorState state,
      Config config) {
    List<Type> argumentTypes = functionalInterfaceMethodType.getParameterTypes();
    int receiverCount = methodReference.kind.isUnbound() ? 1 : 0;
    // set where the trailing arguments are collected into an array
    Type varargsElement = methodReference.varargsElement;
    int varargsIndex = varargsElement == null ? -1 : origMethodType.getParameterTypes().size() - 1;
    NestedTypeVarSubstitutionRepairVisitor visitor =
        new NestedTypeVarSubstitutionRepairVisitor(
            (Symbol.MethodSymbol) methodReference.sym, origMethodType, referentType, state, config);
    Type.MethodType parametersRepaired =
        visitor.repairParameterTypes(i -> {
          int argumentIndex = receiverCount + i;
          if (argumentIndex >= argumentTypes.size()) {
            return null;
          }
          Type argumentType = argumentTypes.get(argumentIndex);
          return i == varargsIndex
              ? new Type.ArrayType(argumentType, state.getSymtab().arrayClass)
              : argumentType;
        });
    Type returnType = visitor.repairReturnType(functionalInterfaceMethodType.getReturnType());
    return visitor.lacksNestedAnnotations
        ? null
        : new Type.MethodType(
            parametersRepaired.getParameterTypes(),
            returnType,
            referentType.getThrownTypes(),
            referentType.tsym);
  }

  private NestedTypeVarSubstitutionRepairVisitor(
      Symbol.MethodSymbol methodSymbol,
      Type.MethodType origMethodType,
      Type.MethodType methodTypeAtCallSite,
      VisitorState state,
      Config config) {
    this.methodSymbol = methodSymbol;
    this.origMethodType = origMethodType;
    this.methodTypeAtCallSite = methodTypeAtCallSite;
    this.state = state;
    this.config = config;
  }

  /**
   * repairs all parameter types at the call site, and then returns a new method type if any
   * parameter type was actually repaired. otherwise, returns {@link #methodTypeAtCallSite}.
   *
   * @param actualArgTypes gives the actual argument type for a parameter index, or {@code null}
   *     where none is known
   */
  // suppress since we want to check for a specific identical Type object to check for changes
  @SuppressWarnings({"ReferenceEquality", "TypeEquals"}) // deliberate reference equality checks
  private Type.MethodType repairParameterTypes(IntFunction<@Nullable Type> actualArgTypes) {
    com.sun.tools.javac.util.List<Type> genericMethodParamTypes =
        origMethodType.getParameterTypes();
    com.sun.tools.javac.util.List<Type> callSiteParamTypes =
        methodTypeAtCallSite.getParameterTypes();
    ListBuffer<Type> updatedArgTypes = new ListBuffer<>();
    boolean changed = false;
    for (int i = 0; i < genericMethodParamTypes.size(); i++) {
      Type callSiteParamType = callSiteParamTypes.get(i);
      Type genericMethodParamType = genericMethodParamTypes.get(i);
      Type actualArgType = actualArgTypes.apply(i);
      if (actualArgType != null) {
        Type repairedType = repairType(genericMethodParamType, actualArgType, callSiteParamType);
        if (repairedType != callSiteParamType) {
          changed = true;
          callSiteParamType = repairedType;
        }
      }
      updatedArgTypes.append(callSiteParamType);
    }
    if (!changed) {
      return methodTypeAtCallSite;
    }
    return new Type.MethodType(
        updatedArgTypes.toList(),
        methodTypeAtCallSite.getReturnType(),
        methodTypeAtCallSite.getThrownTypes(),
        methodTypeAtCallSite.tsym);
  }

  /**
   * Repairs the return type, after the parameter types. Type variables that no parameter type
   * mentions take their nested annotations from {@code targetReturnType}, a supertype of the return
   * type.
   */
  private Type repairReturnType(Type targetReturnType) {
    Type genericReturnType = origMethodType.getReturnType();
    Type callSiteReturnType = methodTypeAtCallSite.getReturnType();
    Type genericSupertype = genericReturnType;
    Type callSiteSupertype = callSiteReturnType;
    // The target of a class type is a class type or void, and repairType does nothing for void.
    if (genericReturnType // mutant: equivalent RemoveConditionalMutator_EQUAL_IF#2 -- see above
            instanceof Type.ClassType
        && targetReturnType instanceof Type.ClassType) {
      Symbol.ClassSymbol targetClass = (Symbol.ClassSymbol) targetReturnType.tsym;
      genericSupertype =
          TypeSubstitutionUtils.asSuper(state.getTypes(), genericReturnType, targetClass, config);
      callSiteSupertype =
          TypeSubstitutionUtils.asSuper(state.getTypes(), callSiteReturnType, targetClass, config);
    }
    if (genericSupertype != null // diff-coverage: ignore -- javac requires a subtype of the target
        && callSiteSupertype != null) { // diff-coverage: ignore -- as above
      // records the substitutions of the type variables in genericSupertype
      var unused = repairType(genericSupertype, targetReturnType, callSiteSupertype);
    }
    return repairType(genericReturnType, callSiteReturnType, callSiteReturnType);
  }

  private Type repairType(Type genericMethodType, Type actualArgType, Type callSiteType) {
    // javac infers List<T> for a target of ? extends List<T> or ? super List<T>
    if (actualArgType instanceof Type.WildcardType wildcard) {
      actualArgType = wildcard.type;
    }
    return genericMethodType.accept(this, new RepairContext(actualArgType, callSiteType));
  }

  @Override
  public Type visitTypeVar(Type.TypeVar typeVar, RepairContext context) {
    // only repair type variables on the invoked method
    if (Objects.equals(typeVar.tsym.owner, methodSymbol)) {
      return repairTypeVarSubstitution(typeVar, context.actualArgType(), context.callSiteType());
    }
    return context.callSiteType();
  }

  /**
   * when this method is called, {@code genericClassType} appears within some level a parameter type
   * for the generic method, {@code context.actualArgType()} is the (NullAway-determined) type of
   * the actual parameter at the same nesting level, and {@code context.callSiteType()} is the
   * javac-determined type for the parameter at the same nesting level.
   *
   * <p>This method recurses through the type arguments of {@code genericClassType}, invoking {@link
   * #repairType(Type, Type, Type)} passing the corresponding type arguments from the actual
   * parameter type and javac-determined call site type. If any repair occurs, returns the repaired
   * type as the new type to be used at this level. (The actual repair logic only kicks in when
   * visiting a nested type variable.)
   */
  @SuppressWarnings({"ReferenceEquality", "TypeEquals"}) // deliberate reference equality checks
  @Override
  public Type visitClassType(Type.ClassType genericClassType, RepairContext context) {
    if (!(context.actualArgType() instanceof Type.ClassType)
        || !(context.callSiteType() instanceof Type.ClassType callSiteClassType)) {
      return keepInferredType(genericClassType, context.callSiteType());
    }
    // the actual type can be a subtype of the javac-inferred call-site type, so convert to the
    // supertype
    Type.ClassType actualClassType =
        (Type.ClassType)
            TypeSubstitutionUtils.asSuper(
                state.getTypes(),
                context.actualArgType(),
                (Symbol.ClassSymbol) callSiteClassType.tsym,
                config);
    if (actualClassType == null) {
      return keepInferredType(genericClassType, context.callSiteType());
    }
    List<Type> genericTypeArgs = genericClassType.getTypeArguments();
    List<Type> actualTypeArgs = actualClassType.getTypeArguments();
    List<Type> callSiteTypeArgs = callSiteClassType.getTypeArguments();
    if (genericTypeArgs.size() != actualTypeArgs.size()
        || genericTypeArgs.size() != callSiteTypeArgs.size()) {
      return keepInferredType(genericClassType, context.callSiteType());
    }
    boolean changed = false;
    ListBuffer<Type> updatedTypeArgs = new ListBuffer<>();
    for (int i = 0; i < genericTypeArgs.size(); i++) {
      Type callSiteTypeArg = callSiteTypeArgs.get(i);
      Type repairedTypeArg =
          repairType(genericTypeArgs.get(i), actualTypeArgs.get(i), callSiteTypeArg);
      if (repairedTypeArg != callSiteTypeArg) {
        changed = true;
      }
      updatedTypeArgs.append(repairedTypeArg);
    }
    Type enclosingType = callSiteClassType.getEnclosingType();
    Type repairedEnclosingType =
        repairType(
            genericClassType.getEnclosingType(), actualClassType.getEnclosingType(), enclosingType);
    if (repairedEnclosingType != enclosingType) {
      changed = true;
    }
    return changed
        ? TypeMetadataBuilder.TYPE_METADATA_BUILDER.createClassType(
            callSiteClassType, repairedEnclosingType, updatedTypeArgs.toList())
        : context.callSiteType();
  }

  /**
   * when this method is called, {@code genericArrayType} appears within some level a parameter type
   * for the generic method, {@code context.actualArgType()} is the (NullAway-determined) type of
   * the actual parameter at the same nesting level, and {@code context.callSiteType()} is the
   * javac-determined type for the parameter at the same nesting level.
   *
   * <p>This method recurses to the component type of {@code genericArrayType}, invoking {@link
   * #repairType(Type, Type, Type)} passing the corresponding component type from the actual
   * parameter type and javac-determined call site type. If any repair occurs, returns the repaired
   * type as the new type to be used at this level. (The actual repair logic only kicks in when
   * visiting a nested type variable.)
   */
  @SuppressWarnings({"ReferenceEquality", "TypeEquals"}) // deliberate reference equality checks
  @Override
  public Type visitArrayType(Type.ArrayType genericArrayType, RepairContext context) {
    if (!(context.actualArgType() instanceof Type.ArrayType actualArrayType)
        || !(context.callSiteType() instanceof Type.ArrayType callSiteArrayType)) {
      return keepInferredType(genericArrayType, context.callSiteType());
    }
    Type callSiteElemType = callSiteArrayType.getComponentType();
    Type repairedElemType =
        repairType(
            genericArrayType.getComponentType(),
            actualArrayType.getComponentType(),
            callSiteElemType);
    return repairedElemType != callSiteElemType
        ? TypeMetadataBuilder.TYPE_METADATA_BUILDER.createArrayType(
            callSiteArrayType, repairedElemType)
        : context.callSiteType();
  }

  /**
   * Leaves the wildcard as javac inferred it, such as {@code ? extends List<T>} for a {@code ?
   * extends V}.
   */
  @Override
  public Type visitWildcardType(Type.WildcardType genericWildcard, RepairContext context) {
    return keepInferredType(genericWildcard, context.callSiteType());
  }

  /**
   * Returns {@code callSiteType} without a repair, and records whether it can lack nested
   * annotations for a type variable of the method that {@code genericType} mentions.
   */
  private Type keepInferredType(Type genericType, Type callSiteType) {
    Type inferredType =
        callSiteType instanceof Type.WildcardType wildcard ? wildcard.type : callSiteType;
    lacksNestedAnnotations |=
        genericType.containsAny(methodSymbol.type.getTypeArguments())
            && hasNestedTypes(inferredType);
    return callSiteType;
  }

  @Override
  public Type visitType(Type type, RepairContext context) {
    return context.callSiteType();
  }

  /**
   * For a javac-determined call site type passed in the position of a type variable from the
   * generic method, update nested types in the call site type based on the corresponding nested
   * types from the actual parameter.
   *
   * @param typeVar the type variable from the generic method
   * @param actualArgType the actual parameter type passed in the type variable's position at the
   *     call site
   * @param callSiteType the type javac determined is passed in the type variable's position at the
   *     call site
   * @return updated type to use at the position in the call site, or {@code callSiteType} if no
   *     repair is needed
   */
  private Type repairTypeVarSubstitution(
      Type.TypeVar typeVar, Type actualArgType, Type callSiteType) {
    Symbol.TypeVariableSymbol typeVarSymbol = (Symbol.TypeVariableSymbol) typeVar.tsym;
    Type repairedSubstitution = repairedSubstitutions.get(typeVarSymbol);
    if (repairedSubstitution != null) {
      // another occurrence of the type variable can have another direct annotation
      return repairNestedTypeVarSubstitutionFromActual(repairedSubstitution, callSiteType);
    }
    repairedSubstitution =
        actualArgType.isRaw() || callSiteType.isRaw()
            ? callSiteType
            : repairNestedTypeVarSubstitutionFromActual(actualArgType, callSiteType);
    repairedSubstitutions.put(typeVarSymbol, repairedSubstitution);
    return repairedSubstitution;
  }

  /**
   * Repairs nested annotations in {@code callSiteType} using the nested types from {@code
   * actualArgType}, while preserving any direct annotations on {@code callSiteType}.
   *
   * <p>So, for class types, if {@code actualArgType} is {@code Foo<@Nullable Bar>} and {@code
   * callSiteType} is {@code @Nullable Foo<Bar>}, we return {@code @Nullable Foo<@Nullable Bar>},
   * using the top-level type from {@code callSiteType} and the type argument from {@code
   * actualArgType}.
   *
   * <p>Similarly, for array types, if {@code actualArgType} is {@code @Nullable Foo []} and {@code
   * callSiteType} is {@code Foo @Nullable []}, we return {@code @Nullable Foo @Nullable []}.
   */
  private Type repairNestedTypeVarSubstitutionFromActual(Type actualArgType, Type callSiteType) {
    // only handle cases where base types are identical for now; javac also reports a capture as the
    // same type as its bound
    if (callSiteType instanceof Type.CapturedType
        || !ASTHelpers.isSameType(actualArgType, callSiteType, state)) {
      lacksNestedAnnotations |= hasNestedTypes(callSiteType);
      return callSiteType;
    }
    if (actualArgType instanceof Type.ClassType actualClassType
        && callSiteType instanceof Type.ClassType callSiteClassType) {
      List<Type> actualTypeArgs = actualClassType.getTypeArguments();
      if (actualTypeArgs.isEmpty()) {
        return callSiteType;
      }
      // use call site type with type arguments from actual
      return TypeMetadataBuilder.TYPE_METADATA_BUILDER.createClassType(
          callSiteClassType, callSiteClassType.getEnclosingType(), actualTypeArgs);
    }
    if (actualArgType instanceof Type.ArrayType actualArrayType
        && callSiteType instanceof Type.ArrayType callSiteArrayType) {
      // use call site type with component type from actual
      return TypeMetadataBuilder.TYPE_METADATA_BUILDER.createArrayType(
          callSiteArrayType, actualArrayType.getComponentType());
    }
    return callSiteType;
  }

  /**
   * Returns whether {@code type} nests other types, so that javac can have dropped annotations from
   * it. The bound of a type variable counts only for a capture, since any other type variable takes
   * the annotations of its declaration.
   */
  private static boolean hasNestedTypes(Type type) {
    if (type instanceof Type.CapturedType capture) {
      return hasNestedTypes(capture.getUpperBound()) || hasNestedTypes(capture.getLowerBound());
    }
    return type instanceof Type.ArrayType
        || type.isParameterized()
        || (type instanceof Type.IntersectionClassType intersection
            && intersection.getExplicitComponents().stream().anyMatch(Type::isParameterized));
  }

  /**
   * The two types being compared while recursively walking the declared generic method parameter
   * type. At each recursive step, the visitor uses {@code actualArgType} as the "ground truth" of
   * nested nullability annotations and applies any repair to the corresponding subtree of {@code
   * callSiteType}.
   *
   * @param actualArgType the subtree of the actual argument type aligned with the current declared
   *     generic method parameter subtree
   * @param callSiteType the subtree of javac's inferred call-site parameter type to repair
   */
  record RepairContext(Type actualArgType, Type callSiteType) {}
}
