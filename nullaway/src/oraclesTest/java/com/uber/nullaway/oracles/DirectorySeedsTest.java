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

import static com.google.common.truth.Truth.assertThat;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A unit read from a directory gets a path javac accepts for its public type, a sample directory
 * becomes one seed, and a seed that mentions {@code NullnessUnspecified} gets a declaration of it.
 */
public class DirectorySeedsTest {

  @Rule public final TemporaryFolder folder = new TemporaryFolder();

  private Path write(String relative, String text) throws IOException {
    Path file = folder.getRoot().toPath().resolve(relative);
    Files.createDirectories(file.getParent());
    return Files.writeString(file, text);
  }

  @Test
  public void aPublicTypeInAPackageGetsItsOwnPath() {
    assertThat(
            DirectorySeeds.pathOf(
                "package com.uber;\nimport x.Y;\npublic final class Foo {}", "Bar.java"))
        .isEqualTo("com/uber/Foo.java");
  }

  @Test
  public void aPublicTypeBehindAnAnnotationGetsItsOwnPath() {
    assertThat(
            DirectorySeeds.pathOf(
                "package p; public @SuppressWarnings(\"x\") class Main { public static class In {} }",
                "Bar.java"))
        .isEqualTo("p/Main.java");
  }

  @Test
  public void aUnitWithoutAPublicTypeKeepsItsFileName() {
    assertThat(DirectorySeeds.pathOf("package p;\nclass Foo {}", "Bar.java"))
        .isEqualTo("p/Bar.java");
  }

  @Test
  public void aNestedPublicTypeDoesNotNameTheUnit() {
    assertThat(
            DirectorySeeds.pathOf(
                "package p; class A { public static class Builder {} }", "Bar.java"))
        .isEqualTo("p/Bar.java");
  }

  @Test
  public void aPackageOrAPublicTypeInACommentDoesNotNameTheUnit() {
    assertThat(
            DirectorySeeds.pathOf(
                """
                /*
                package q;
                the public class Foo
                */
                public class Bar {}
                """,
                "Baz.java"))
        .isEqualTo("Bar.java");
  }

  @Test
  public void aSampleDirectoryIsOneSeedBesideEachTopLevelFile() throws IOException {
    write("samples/Top.java", "class Top {}");
    write("samples/multi/p/A.java", "package p; public class A {}");
    write("samples/multi/p/B.java", "package p; public class B extends A {}");
    assertThat(
            DirectorySeeds.samples(folder.getRoot().toPath().resolve("samples")).stream()
                .map(s -> s.name() + " " + s.sources().stream().map(Source::path).toList())
                .toList())
        .containsExactly("samples/Top.java [Top.java]", "samples/multi/ [p/A.java, p/B.java]")
        .inOrder();
  }

  @Test
  public void unitsWithoutPublicTypesInOnePackageKeepDistinctPaths() throws IOException {
    // Javac reports a warning, and a relation a change, under the path of its unit.
    write("dir/p/A.java", "package p; class A {}");
    write("dir/p/B.java", "package p; class B {}");
    assertThat(
            DirectorySeeds.samples(folder.getRoot().toPath()).get(0).sources().stream()
                .map(Source::path)
                .toList())
        .containsExactly("p/A.java", "p/B.java");
  }

  @Test
  public void unitsOfOneFileNameAndPackageGetDistinctPaths() throws IOException {
    write("dir/one/X.java", "package p; class A {}");
    write("dir/three/X.java", "package p; class C {}");
    write("dir/two/X.java", "package p; class B {}");
    assertThat(DirectorySeeds.samples(folder.getRoot().toPath()).get(0).sources())
        .containsExactly(
            new Source("p/X.java", "package p; class A {}"),
            new Source("p/X_2.java", "package p; class C {}"),
            new Source("p/X_3.java", "package p; class B {}"));
  }

  @Test
  public void aSeedThatMentionsNullnessUnspecifiedGetsItsDeclaration() throws IOException {
    write("U.java", "class U { @NullnessUnspecified Object o; }");
    assertThat(DirectorySeeds.samples(folder.getRoot().toPath()).get(0).sources().get(1).path())
        .isEqualTo("org/jspecify/annotations/NullnessUnspecified.java");
  }

  @Test
  public void aNullMarkedVariantFollowsEachFileThatLacksTheAnnotation() throws IOException {
    write("langtools/gen/T.java", "class T {}");
    write("langtools/gen/U.java", "@NullMarked class U {}");
    assertThat(
            DirectorySeeds.perFile(folder.getRoot().toPath().resolve("langtools"), true).stream()
                .map(s -> s.name() + ": " + s.sources().get(0).text())
                .toList())
        .containsExactly(
            "langtools/gen/T.java: class T {}",
            "langtools/gen/T.java null-marked: "
                + "@org.jspecify.annotations.NullMarked class T {}",
            "langtools/gen/U.java: @NullMarked class U {}")
        .inOrder();
  }

  @Test
  public void aFileNameWithCharactersAUriEscapesCompilesAndKeepsItsPath() throws IOException {
    write("B [1] copy%20.java", "package p; class B { Object o = null; }");
    Seed seed = DirectorySeeds.perFile(folder.getRoot().toPath(), false).get(0);
    Source source = seed.sources().get(0);
    assertThat(source.path()).isEqualTo("p/B [1] copy%20.java");
    assertThat(
            new Compiler()
                    .runNullAway(
                        List.of(source), List.of("-XepOpt:NullAway:AnnotatedPackages=p"), null)
                    .warnings()
                    .stream()
                    .map(Compiler.Warning::path))
        .containsExactly("p/B [1] copy%20.java");
  }

  @Test
  public void aNestedFileHasTheSameSeedNameOnWindows() throws IOException {
    try (FileSystem windows = Jimfs.newFileSystem(Configuration.windows())) {
      Path root = windows.getPath("C:\\langtools");
      Files.createDirectories(root.resolve("gen"));
      Files.writeString(root.resolve("gen").resolve("T.java"), "class T {}");
      assertThat(DirectorySeeds.perFile(root, false).stream().map(Seed::name))
          .containsExactly("langtools/gen/T.java");
    }
  }

  @Test
  public void aSeedThatDeclaresNullnessUnspecifiedGetsNoSecondDeclaration() throws IOException {
    write("dir/A.java", "class A { @org.jspecify.annotations.NullnessUnspecified Object o; }");
    write(
        "dir/NullnessUnspecified.java",
        "package org.jspecify.annotations; public @interface NullnessUnspecified {}");
    assertThat(
            DirectorySeeds.samples(folder.getRoot().toPath()).get(0).sources().stream()
                .map(Source::path)
                .toList())
        .containsExactly("A.java", "org/jspecify/annotations/NullnessUnspecified.java");
  }
}
