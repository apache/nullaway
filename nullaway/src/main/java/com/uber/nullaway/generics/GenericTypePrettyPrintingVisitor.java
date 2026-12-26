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

import com.google.errorprone.VisitorState;
import com.google.errorprone.util.ASTHelpers;
import com.sun.tools.javac.code.Attribute;
import com.sun.tools.javac.code.BoundKind;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.code.Types;
import com.uber.nullaway.Config;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Prints a Java type and records the text ranges requested by the diagnostic. Class, variable,
 * capture and array nodes retain nullable annotations. Type variables can also carry a non-null
 * projection. Wildcards print their constraint, without annotations on the wildcard itself.
 */
final class GenericTypePrettyPrintingVisitor
    extends Types.DefaultTypeVisitor<@Nullable Void, @Nullable Void> {

  /** UTF-16 offsets, nesting depth and one-based mismatch numbers for one printed node. */
  record Range(int start, int end, int depth, List<Integer> indices) {}

  private final VisitorState state;
  private final @Nullable Config config;
  private final List<@Nullable TypePath> markedPaths;
  private final StringBuilder text = new StringBuilder();
  private final List<Range> ranges = new ArrayList<>();
  private TypePath currentPath = TypePath.root();
  private int depth;

  GenericTypePrettyPrintingVisitor(
      VisitorState state, List<@Nullable TypePath> markedPaths, @Nullable Config config) {
    this.state = state;
    this.markedPaths = markedPaths;
    this.config = config;
  }

  /** Prints one type, collecting ranges for each requested position that appears in the text. */
  String print(Type type) {
    append(type);
    return text.toString();
  }

  List<Range> ranges() {
    return ranges;
  }

  /** Marks a node once even if several mismatches share it. */
  private void append(Type type) {
    appendMarked(
        () -> {
          type.accept(this, null);
        });
  }

  /** Renders one fragment, wrapping the text it adds in a range when a mark reaches this node. */
  private void appendMarked(Runnable render) {
    List<Integer> indices = null;
    for (int i = 0; i < markedPaths.size(); i++) {
      TypePath path = markedPaths.get(i);
      if (path != null && path.reachesSameNodeAs(currentPath)) {
        if (indices == null) {
          indices = new ArrayList<>();
        }
        indices.add(i + 1);
      }
    }
    if (indices == null) {
      render.run();
      return;
    }
    int start = text.length();
    depth++;
    render.run();
    depth--;
    ranges.add(new Range(start, text.length(), depth, indices));
  }

  /** Appends the child at the given step and restores the parent path for the next sibling. */
  private void descend(TypePath.Step step, Type child) {
    TypePath parent = currentPath;
    currentPath = parent.then(step);
    append(child);
    currentPath = parent;
  }

  @Override
  public @Nullable Void visitWildcardType(Type.WildcardType t, @Nullable Void unused) {
    text.append(t.kind);
    if (t.kind != BoundKind.UNBOUND) {
      descend(
          t.kind == BoundKind.EXTENDS
              ? TypePath.Step.wildcardUpperBound()
              : TypePath.Step.wildcardLowerBound(),
          t.type);
    }
    return null;
  }

  @Override
  public @Nullable Void visitClassType(Type.ClassType t, @Nullable Void unused) {
    if (t instanceof Type.IntersectionClassType intersection) {
      String separator = "";
      for (var component : intersection.getBounds()) {
        text.append(separator);
        ((Type) component).accept(this, null);
        separator = " & ";
      }
      return null;
    }
    if (t.tsym.isAnonymous()) {
      appendNullness(t, text);
      Types types = state.getTypes();
      var interfaces = types.interfaces(t);
      Type base = interfaces.isEmpty() ? types.supertype(t) : interfaces.head;
      text.append("<anonymous ");
      base.accept(this, null);
      text.append('>');
      return null;
    }
    Type enclosing = t.getEnclosingType();
    if (!ASTHelpers.isSameType(enclosing, Type.noType, state)) {
      descend(TypePath.Step.enclosingType(), enclosing);
      text.append('.');
    }
    appendNullness(t, text);
    text.append(t.tsym.getSimpleName());
    if (t.getTypeArguments().nonEmpty()) {
      text.append('<');
      int index = 0;
      for (Type argument : t.getTypeArguments()) {
        if (index > 0) {
          text.append(", ");
        }
        descend(TypePath.Step.typeArgument(index++, null), argument);
      }
      text.append('>');
    }
    return null;
  }

  /** Prints non-null projections on variables, where omitting the qualifier changes the type. */
  private void appendNullness(Type t, StringBuilder sb) {
    if (config != null
        && t instanceof Type.TypeVar
        && !(t instanceof Type.CapturedType)
        && GenericsUtils.isAnnotatedAsNonNull(t, config)) {
      sb.append("@NonNull ");
      return;
    }
    for (Attribute.TypeCompound compound : t.getAnnotationMirrors()) {
      if (compound.type.tsym.getSimpleName().contentEquals("Nullable")) {
        sb.append("@Nullable ");
        break;
      }
    }
  }

  @Override
  public @Nullable Void visitTypeVar(Type.TypeVar t, @Nullable Void unused) {
    appendNullness(t, text);
    text.append(t.tsym.getSimpleName());
    return null;
  }

  @Override
  public @Nullable Void visitCapturedType(Type.CapturedType t, @Nullable Void unused) {
    appendNullness(t, text);
    text.append("capture of ");
    t.wildcard.accept(this, null);
    return null;
  }

  @Override
  public @Nullable Void visitArrayType(Type.ArrayType t, @Nullable Void unused) {
    // javac keeps a dimension's nullness on the ArrayType node of the dimension it describes,
    // and the written form puts it right before that dimension's bracket pair, outermost
    // dimension first, as in Integer[] @Nullable []. Rendering the chain outside-in keeps every
    // annotation at its written position; rendering element-first would place an inner
    // dimension's nullness next to the base type, where it reads as the opposite nullness.
    List<Type.ArrayType> dimensions = new ArrayList<>();
    Type element = t;
    while (element instanceof Type.ArrayType array) {
      dimensions.add(array);
      element = array.elemtype;
    }
    TypePath parent = currentPath;
    // the element comes first in the written form, at the end of the path steps
    currentPath = parent;
    for (int i = 0; i < dimensions.size(); i++) {
      currentPath = currentPath.then(TypePath.Step.arrayElement());
    }
    append(element);
    // then each dimension's nullness immediately before its own bracket pair; the outermost
    // dimension is the node this visit renders, whose mark already wraps the whole rendering,
    // so only deeper dimensions carry their own mark
    for (int i = 0; i < dimensions.size(); i++) {
      Type.ArrayType dimension = dimensions.get(i);
      if (i == 0) {
        text.append(' ');
        appendNullness(dimension, text);
        text.append("[]");
        continue;
      }
      currentPath = parent;
      for (int j = 0; j < i; j++) {
        currentPath = currentPath.then(TypePath.Step.arrayElement());
      }
      appendMarked(
          () -> {
            text.append(' ');
            appendNullness(dimension, text);
            text.append("[]");
          });
    }
    currentPath = parent;
    return null;
  }

  @Override
  public @Nullable Void visitErrorType(Type.ErrorType t, @Nullable Void unused) {
    text.append(t.tsym.getSimpleName());
    return null;
  }

  @Override
  public @Nullable Void visitType(Type t, @Nullable Void unused) {
    text.append(t);
    return null;
  }
}
