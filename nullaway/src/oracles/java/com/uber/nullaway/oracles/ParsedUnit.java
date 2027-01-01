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

package com.uber.nullaway.oracles;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.Iterables;
import com.google.errorprone.FileObjects;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Locale;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * A compilation unit parsed without attribution, together with the source positions of its trees.
 *
 * <p>Parsing needs no classpath, so a unit that references types the oracles cannot resolve still
 * parses. A unit with a syntax error parses too, into a tree javac has repaired; callers that edit
 * the text rely on the compilation that follows to reject such a unit.
 *
 * @param unit the parsed tree
 * @param text the text the tree was parsed from
 * @param positions start and end offsets into {@code text} for every tree in {@code unit}
 */
record ParsedUnit(CompilationUnitTree unit, String text, SourcePositions positions) {

  private static final JavaCompiler JAVAC = ToolProvider.getSystemJavaCompiler();

  /**
   * The file manager every parse shares. A task that only parses never closes the file manager it
   * would otherwise create, so a fresh one per parse leaves its open jar files behind.
   */
  private static final StandardJavaFileManager FILE_MANAGER =
      JAVAC.getStandardFileManager(null, Locale.ROOT, UTF_8);

  /** Parses {@code source}, reporting its path as {@code source.path()}. */
  static ParsedUnit parse(Source source) {
    JavacTask task =
        (JavacTask)
            JAVAC.getTask(
                null,
                FILE_MANAGER,
                diagnostic -> {},
                List.of("-proc:none"),
                null,
                List.of(FileObjects.forSourceLines(source.path(), source.text())));
    try {
      CompilationUnitTree unit = Iterables.getOnlyElement(task.parse());
      return new ParsedUnit(unit, source.text(), Trees.instance(task).getSourcePositions());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Returns the offset of the first character of {@code tree}, or -1 if javac recorded none. */
  @SuppressWarnings("removal")
  int start(Tree tree) {
    // The overload taking only the tree is missing from JDK 17, which NullAway supports.
    return (int) positions.getStartPosition(unit, tree);
  }

  /**
   * Returns the offset just past the last character of {@code tree}, or -1 if javac recorded none.
   */
  @SuppressWarnings("removal")
  int end(Tree tree) {
    return (int) positions.getEndPosition(unit, tree);
  }

  /** Returns the text of {@code tree}, which must have both positions. */
  String textOf(Tree tree) {
    return text.substring(start(tree), end(tree));
  }
}
