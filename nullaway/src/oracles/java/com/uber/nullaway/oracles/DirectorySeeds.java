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

import com.google.common.collect.ImmutableList;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.Tree;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import javax.lang.model.element.Modifier;

/**
 * Reads seeds from Java sources outside the NullAway tests, such as the JSpecify samples and the
 * javac tests in the JDK repository.
 *
 * <p>A unit's path comes from its package and its public top-level type, as {@link #pathOf} derives
 * it, so that javac accepts the unit wherever the file lies. Each unit of a seed has a path of its
 * own, since a warning and a change name their unit by its path. A seed that mentions {@code
 * NullnessUnspecified}, which the JSpecify samples use and the JSpecify 1.0 jar lacks, gets one
 * more unit that declares that annotation.
 */
final class DirectorySeeds {

  /** A declaration of {@code @NullnessUnspecified} as a type-use annotation with no members. */
  private static final Source NULLNESS_UNSPECIFIED =
      new Source(
          "org/jspecify/annotations/NullnessUnspecified.java",
          """
          package org.jspecify.annotations;
          import java.lang.annotation.ElementType;
          import java.lang.annotation.Retention;
          import java.lang.annotation.RetentionPolicy;
          import java.lang.annotation.Target;
          @Retention(RetentionPolicy.RUNTIME)
          @Target(ElementType.TYPE_USE)
          public @interface NullnessUnspecified {}
          """);

  private DirectorySeeds() {}

  /**
   * Returns {@code <package dirs>/<public top-level type>.java} for {@code text}, or {@code
   * <package dirs>/<fileName>} when the unit declares no such type.
   */
  static String pathOf(String text, String fileName) {
    CompilationUnitTree unit = ParsedUnit.parse(new Source(fileName, text)).unit();
    ExpressionTree pkg = unit.getPackageName();
    String dir = pkg == null ? "" : pkg.toString().replace('.', '/') + "/";
    for (Tree declaration : unit.getTypeDecls()) {
      if (declaration instanceof ClassTree type
          && type.getModifiers().getFlags().contains(Modifier.PUBLIC)) {
        return dir + type.getSimpleName() + ".java";
      }
    }
    return dir + fileName;
  }

  /**
   * Returns one seed per {@code .java} file under {@code root}, at any depth, in path order, named
   * after {@code root} and the path of the file below it, such as {@code langtools/gen/Test.java}
   * on every platform. With {@code nullMarked}, each seed is followed by its {@link
   * AnnotationMutator#nullMarked} variant when that differs.
   */
  static ImmutableList<Seed> perFile(Path root, boolean nullMarked) {
    ImmutableList.Builder<Seed> seeds = ImmutableList.builder();
    for (Path file : javaFiles(root, Integer.MAX_VALUE)) {
      List<String> below = new ArrayList<>();
      root.relativize(file).forEach(name -> below.add(name.toString()));
      Seed seed = seed(nameOf(root) + "/" + String.join("/", below), List.of(file));
      seeds.add(seed);
      if (nullMarked) {
        Seed marked = AnnotationMutator.nullMarked(seed);
        if (!marked.sources().equals(seed.sources())) {
          seeds.add(new Seed(seed.name() + " null-marked", marked.sources()));
        }
      }
    }
    return seeds.build();
  }

  /**
   * Returns the seeds of a directory laid out as the JSpecify samples are: each {@code .java} file
   * directly in {@code root} is one seed, and each subdirectory is one seed of every {@code .java}
   * file under it.
   */
  static ImmutableList<Seed> samples(Path root) {
    ImmutableList.Builder<Seed> seeds = ImmutableList.builder();
    for (Path file : javaFiles(root, 1)) {
      seeds.add(seed(nameOf(root) + "/" + file.getFileName(), List.of(file)));
    }
    try (Stream<Path> children = Files.list(root)) {
      for (Path dir : children.filter(Files::isDirectory).sorted().toList()) {
        List<Path> files = javaFiles(dir, Integer.MAX_VALUE);
        if (!files.isEmpty()) {
          seeds.add(seed(nameOf(root) + "/" + dir.getFileName() + "/", files));
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return seeds.build();
  }

  /**
   * Returns the last name of {@code root}, which a seed name starts with so that files of two
   * directories stay apart. The full path would tie a known finding to one machine.
   */
  private static String nameOf(Path root) {
    Path name = root.toAbsolutePath().normalize().getFileName();
    return name == null ? "" : name.toString();
  }

  /**
   * Returns the {@code .java} files under {@code root}, at most {@code depth} levels down, sorted.
   */
  private static List<Path> javaFiles(Path root, int depth) {
    try (Stream<Path> walk = Files.walk(root, depth)) {
      return walk.filter(p -> p.toString().endsWith(".java") && Files.isRegularFile(p))
          .sorted()
          .toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Returns a seed named {@code name} of {@code files}, plus a declaration of {@code
   * NullnessUnspecified} if one of them mentions it and none declares it. A unit whose path another
   * unit has already gets a number at the end of its file name.
   */
  private static Seed seed(String name, List<Path> files) {
    ImmutableList.Builder<Source> sources = ImmutableList.builder();
    Set<String> paths = new HashSet<>();
    boolean unspecified = false;
    for (Path file : files) {
      String text;
      try {
        // Some javac tests are not UTF-8; a replaced character only makes the unit invalid.
        text = new String(Files.readAllBytes(file), UTF_8);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      unspecified |= text.contains("NullnessUnspecified");
      String path = pathOf(text, file.getFileName().toString());
      String unique = path;
      for (int i = 2; !paths.add(unique); i++) {
        unique = path.replaceFirst("\\.java$", "_" + i + ".java");
      }
      sources.add(new Source(unique, text));
    }
    if (unspecified && paths.add(NULLNESS_UNSPECIFIED.path())) {
      sources.add(NULLNESS_UNSPECIFIED);
    }
    return new Seed(name, sources.build());
  }
}
