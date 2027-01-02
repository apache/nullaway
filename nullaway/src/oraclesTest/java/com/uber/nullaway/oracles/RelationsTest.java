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
import static com.google.common.truth.Truth.assertWithMessage;

import com.google.common.collect.ImmutableList;
import com.uber.nullaway.oracles.Relation.Change;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.Test;

/**
 * Each relation rewrites a seed into a program Java gives the same meaning, keeps every line on its
 * line number, and yields no variant where the rewrite would change the meaning.
 */
public class RelationsTest {

  private static ImmutableList<ImmutableList<Source>> variants(
      Relation relation, Source... sources) {
    return relation.variants(new Seed("seed", ImmutableList.copyOf(sources)));
  }

  /**
   * Returns the text of the single unit in the first variant of {@code relation} over {@code text}.
   */
  private static String rewritten(Relation relation, String text) {
    ImmutableList<ImmutableList<Source>> variants = variants(relation, new Source("A.java", text));
    assertWithMessage("variants of %s for:\n%s", relation.name(), text).that(variants).isNotEmpty();
    return variants.get(0).get(0).text();
  }

  @Test
  public void parenthesesWrapAReturnedExpressionAndACallReceiver() {
    assertThat(
            rewritten(
                SyntacticRelations.PARENTHESES,
                "class A { String f(String s) { return s.trim().trim(); } }"))
        .isEqualTo("class A { String f(String s) { return ((s.trim()).trim()); } }");
  }

  @Test
  public void nullCheckSwapExchangesTheOperandsAroundTheOperator() {
    assertThat(
            rewritten(
                SyntacticRelations.NULL_CHECK_SWAP,
                "class A { boolean f(Object o) { return o != null; } }"))
        .isEqualTo("class A { boolean f(Object o) { return null != o; } }");
  }

  @Test
  public void nullCheckNegationRewritesNotEqualsAsANegatedEquals() {
    assertThat(
            rewritten(
                SyntacticRelations.NULL_CHECK_NEGATION,
                "class A { boolean f(Object o) { return o != null; } }"))
        .isEqualTo("class A { boolean f(Object o) { return !(o == null); } }");
  }

  @Test
  public void splitDeclarationKeepsTheLineBreakAfterTheEqualsSign() {
    assertThat(
            rewritten(
                SyntacticRelations.SPLIT_DECLARATION,
                "class A {\n  void f() {\n    Object o =\n        new Object();\n  }\n}\n"))
        .isEqualTo("class A {\n  void f() {\n    Object o ; o =\n        new Object();\n  }\n}\n");
  }

  @Test
  public void splitDeclarationLeavesAnAnnotatedDeclaration() {
    assertThat(
            variants(
                SyntacticRelations.SPLIT_DECLARATION,
                new Source(
                    "A.java",
                    "class A { void f() { @SuppressWarnings(\"x\") Object o = null; } }")))
        .isEmpty();
  }

  @Test
  public void packageNullMarkedMovesTheAnnotationIntoANewPackageInfo() {
    assertThat(
            variants(
                SyntacticRelations.PACKAGE_NULL_MARKED,
                new Source("p/A.java", "package p;\n@NullMarked class A {}\n"),
                new Source("p/B.java", "package p;\n@NullMarked class B {}\n")))
        .containsExactly(
            ImmutableList.of(
                new Source("p/A.java", "package p;\n class A {}\n"),
                new Source("p/B.java", "package p;\n class B {}\n"),
                new Source(
                    "p/package-info.java", "@org.jspecify.annotations.NullMarked\npackage p;\n")));
  }

  @Test
  public void packageNullMarkedLeavesAPackageWithAnUnmarkedClass() {
    assertThat(
            variants(
                SyntacticRelations.PACKAGE_NULL_MARKED,
                new Source("p/A.java", "package p;\n@NullMarked class A {}\n"),
                new Source("p/B.java", "package p;\nclass B {}\n")))
        .isEmpty();
  }

  @Test
  public void castWrapsAnArgumentInACastToItsOwnType() {
    assertThat(
            rewritten(
                AttributedRelations.CAST,
                "class A { void g(String s) {} void f(String s) { g(s); } }"))
        .isEqualTo(
            "class A { void g(String s) {} void f(String s) { g((java.lang.String) (s)); } }");
  }

  @Test
  public void castLeavesTheResultOfAGenericMethodCall() {
    assertThat(
            rewritten(
                AttributedRelations.CAST,
                "class A { String f(String s) { return java.util.Objects.requireNonNull(s); } }"))
        .isEqualTo(
            "class A { String f(String s) { return java.util.Objects.requireNonNull((java.lang.String) (s)); } }");
  }

  @Test
  public void lambdaBecomesAnAnonymousClassOfAnInterfaceFromTheSeed() {
    assertThat(
            rewritten(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                "class A { interface F { String apply(String s); } F f = s -> s.trim(); }"))
        .isEqualTo(
            "class A { interface F { String apply(String s); } F f = new A.F() { @Override public"
                + " java.lang.String apply(java.lang.String s) { return s.trim(); } }; }");
  }

  @Test
  public void lambdaOfAnInterfaceFromAClassFileStaysALambda() {
    assertThat(
            variants(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                new Source(
                    "A.java",
                    "class A { java.util.function.Function<String, String> f = s -> s.trim(); }")))
        .isEmpty();
  }

  @Test
  public void lambdaPassedToAGenericMethodStaysALambda() {
    assertThat(
            variants(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                new Source(
                    "A.java",
                    "class A { interface F { String apply(String s); }"
                        + " static <T> void take(T t, F f) {} void g() { take(\"x\", s -> s); } }")))
        .isEmpty();
  }

  @Test
  public void nullCheckSwapLeavesOperandsOnDifferentLines() {
    assertThat(
            variants(
                SyntacticRelations.NULL_CHECK_SWAP,
                new Source("A.java", "class A { boolean f(Object o) { return o\n == null; } }")))
        .isEmpty();
  }

  @Test
  public void nullCheckNegationRewritesTheOperatorAndNotAnOperatorInAComment() {
    assertThat(
            rewritten(
                SyntacticRelations.NULL_CHECK_NEGATION,
                "class A { boolean f(Object o) { return o /* != */ != null; } }"))
        .isEqualTo("class A { boolean f(Object o) { return !(o /* != */ == null); } }");
  }

  @Test
  public void lambdaCallingADefaultMethodNameOfItsInterfaceStaysALambda() {
    assertThat(
            variants(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                new Source(
                    "A.java",
                    "class A { interface F { String get(); default String foo() { return \"\"; } }"
                        + " String foo() { return null; } F f = () -> foo(); }")))
        .isEmpty();
  }

  @Test
  public void lambdaWhoseInterfaceHasOtherNullnessDefaultsStaysALambda() {
    assertThat(
            variants(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                new Source(
                    "A.java",
                    "@org.jspecify.annotations.NullMarked class A {"
                        + " @org.jspecify.annotations.NullUnmarked interface F { Object get(); }"
                        + " F f = () -> null; }")))
        .isEmpty();
  }

  @Test
  public void lambdaWithAnAnnotatedInferredParameterStaysALambda() {
    assertThat(
            variants(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                new Source(
                    "A.java",
                    "class A { interface F { String apply(String s); }"
                        + " F f = (@org.jspecify.annotations.Nullable var s) -> s; }")))
        .isEmpty();
  }

  @Test
  public void lambdaWithAVarParameterBecomesAnAnonymousClassWithTheDeclaredType() {
    assertThat(
            rewritten(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                "class A { interface F { String apply(String s); } F f = (var s) -> s.trim(); }"))
        .isEqualTo(
            "class A { interface F { String apply(String s); } F f = new A.F() { @Override public"
                + " java.lang.String apply(java.lang.String s) { return s.trim(); } }; }");
  }

  @Test
  public void lambdaWithExplicitParametersAndVoidResultIsRewrittenAcrossNullnessScopes() {
    assertThat(
            rewritten(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                "@org.jspecify.annotations.NullMarked class A { interface F {"
                    + " @org.jspecify.annotations.NullUnmarked void apply(Object o); }"
                    + " F f = (Object o) -> o.toString(); }"))
        .isEqualTo(
            "@org.jspecify.annotations.NullMarked class A { interface F {"
                + " @org.jspecify.annotations.NullUnmarked void apply(Object o); }"
                + " F f = new A.F() { @Override public void apply(Object o) { o.toString(); } }; }");
  }

  @Test
  public void splitDeclarationSplitsTheLastOfSeveralVariables() {
    assertThat(
            rewritten(
                SyntacticRelations.SPLIT_DECLARATION, "class A { void f() { int p = 1, q = 2; } }"))
        .isEqualTo("class A { void f() { int p = 1, q ; q = 2; } }");
  }

  @Test
  public void lambdaPassedToANonGenericMethodBecomesAnAnonymousClass() {
    assertThat(
            rewritten(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                "class A { interface F { String apply(String s); }"
                    + " static void take(F f) {} void g() { take(s -> s); } }"))
        .isEqualTo(
            "class A { interface F { String apply(String s); }"
                + " static void take(F f) {} void g() { take(new A.F() { @Override public"
                + " java.lang.String apply(java.lang.String s) { return s; } }); } }");
  }

  @Test
  public void lambdaCallingAnObjectMethodByItsSimpleNameStaysALambda() {
    assertThat(
            variants(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                new Source(
                    "A.java",
                    "class A { interface F { String apply(String s); } F f = s -> toString(); }")))
        .isEmpty();
  }

  @Test
  public void castLeavesAParenthesizedGenericMethodCall() {
    assertThat(
            rewritten(
                AttributedRelations.CAST,
                "class A { static <T> T id(T t) { return t; } Object f(Object y) { return (id(y)); } }"))
        .isEqualTo(
            "class A { static <T> T id(T t) { return t; }"
                + " Object f(Object y) { return (id((java.lang.Object) (y))); } }");
  }

  @Test
  public void castLeavesAConditional() {
    assertThat(
            variants(
                AttributedRelations.CAST,
                new Source(
                    "A.java", "class A { String f(boolean b, String s) { return b ? s : s; } }")))
        .isEmpty();
  }

  @Test
  public void lambdaWithAnInferredReferenceParameterAcrossNullnessScopesStaysALambda() {
    assertThat(
            variants(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                new Source(
                    "A.java",
                    "@org.jspecify.annotations.NullMarked class A {"
                        + " @org.jspecify.annotations.NullUnmarked interface F { void apply(Object o); }"
                        + " F f = o -> {}; }")))
        .isEmpty();
  }

  @Test
  public void lambdaWithAnInferredPrimitiveParameterIsRewrittenAcrossNullnessScopes() {
    assertThat(
            rewritten(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                "@org.jspecify.annotations.NullMarked class A {"
                    + " @org.jspecify.annotations.NullUnmarked interface F { void apply(int i); }"
                    + " F f = i -> {}; }"))
        .isEqualTo(
            "@org.jspecify.annotations.NullMarked class A {"
                + " @org.jspecify.annotations.NullUnmarked interface F { void apply(int i); }"
                + " F f = new A.F() { @Override public void apply(int i) {} }; }");
  }

  @Test
  public void lambdaReturningAReferenceFromAnInterfaceInAnotherPackageStaysALambda() {
    assertThat(
            variants(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                new Source("p/F.java", "package p; public interface F { Object get(); }"),
                new Source("q/A.java", "package q; class A { p.F f = () -> null; }")))
        .isEmpty();
  }

  @Test
  public void lambdaUnderAMarkedClassOfAMarkedPackageWithAnUnmarkedInterfaceStaysALambda() {
    assertThat(
            variants(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                new Source(
                    "p/package-info.java", "@org.jspecify.annotations.NullMarked package p;"),
                new Source("p/F.java", "package p; interface F { Object get(); }"),
                new Source(
                    "p/A.java",
                    "package p; @org.jspecify.annotations.NullMarked class A { F f = () -> null; }")))
        .isEmpty();
  }

  @Test
  public void parenthesesLeaveAnExpressionThatSpansLines() {
    assertThat(
            variants(
                SyntacticRelations.PARENTHESES,
                new Source("A.java", "class A { String f(String s) { return s\n.trim(); } }")))
        .isEmpty();
  }

  @Test
  public void castLeavesAnExpressionThatSpansLines() {
    assertThat(
            variants(
                AttributedRelations.CAST,
                new Source("A.java", "class A { String f(String s) { return s\n.trim(); } }")))
        .isEmpty();
  }

  @Test
  public void simpleNamesShortenATypeAndATypeUseAnnotationAndImportBothOnThePackageLine() {
    assertThat(
            rewritten(
                ImportRelations.SIMPLE_NAMES,
                """
                package p;
                class A { java.util.@org.jspecify.annotations.Nullable List<String> f; }
                """))
        .isEqualTo(
            """
            package p; import java.util.List; import org.jspecify.annotations.Nullable;
            class A { @Nullable List<String> f; }
            """);
  }

  @Test
  public void simpleNamesImportAtTheStartOfAUnitWithNoPackageOrImports() {
    assertThat(
            rewritten(
                ImportRelations.SIMPLE_NAMES,
                "class A { @org.jspecify.annotations.Nullable Object f; }"))
        .isEqualTo("import org.jspecify.annotations.Nullable; class A { @Nullable Object f; }");
  }

  @Test
  public void simpleNamesShortenOnlyOneOfTwoClassesThatShareASimpleName() {
    assertThat(
            rewritten(
                ImportRelations.SIMPLE_NAMES,
                "class A { java.util.List<String> f; java.awt.List g; }"))
        .isEqualTo("import java.util.List; class A { List<String> f; java.awt.List g; }");
  }

  @Test
  public void simpleNamesShortenTheSupertypeOfAnAnonymousClass() {
    // javac synthesizes trees for it whose positions do not span their text.
    assertThat(
            rewritten(
                ImportRelations.SIMPLE_NAMES,
                "class A { Object o = new java.util.ArrayList<String>() {}; }"))
        .isEqualTo(
            "import java.util.ArrayList; class A { Object o = new ArrayList<String>() {}; }");
  }

  @Test
  public void simpleNamesLeaveANameImportedFromAnotherPackage() {
    assertThat(
            variants(
                ImportRelations.SIMPLE_NAMES,
                new Source(
                    "A.java", "import java.awt.List; class A { java.util.List<String> f; }")))
        .isEmpty();
  }

  @Test
  public void simpleNamesAddNoImportForAClassTheUnitImportsAlready() {
    assertThat(
            rewritten(
                ImportRelations.SIMPLE_NAMES,
                "import java.util.List; class A { java.util.List<String> f; List<String> g; }"))
        .isEqualTo("import java.util.List; class A { List<String> f; List<String> g; }");
  }

  @Test
  public void simpleNamesLeaveANameOfATypeParameter() {
    assertThat(
            variants(
                ImportRelations.SIMPLE_NAMES,
                new Source("A.java", "class A<List> { java.util.List<String> f; }")))
        .isEmpty();
  }

  @Test
  public void simpleNamesImportOnTheFirstImportLineOfAUnitWithNoPackage() {
    assertThat(
            rewritten(
                ImportRelations.SIMPLE_NAMES,
                """
                import java.util.Map;
                class A { java.util.List<String> f; Map<String, String> m; }
                """))
        .isEqualTo(
            """
            import java.util.Map; import java.util.List;
            class A { List<String> f; Map<String, String> m; }
            """);
  }

  @Test
  public void simpleNamesShadowAClassOfTheSamePackageThatTheUnitNeverNames() {
    assertThat(
            variants(
                    ImportRelations.SIMPLE_NAMES,
                    new Source("p/List.java", "package p; class List {}"),
                    new Source("p/A.java", "package p; class A { java.util.List<String> f; }"))
                .get(0)
                .get(1)
                .text())
        .isEqualTo("package p; import java.util.List; class A { List<String> f; }");
  }

  @Test
  public void simpleNamesLeaveANameTheUnitDeclares() {
    assertThat(
            variants(
                ImportRelations.SIMPLE_NAMES,
                new Source("A.java", "class A { class List {} java.util.List<String> f; }")))
        .isEmpty();
  }

  @Test
  public void simpleNamesLeaveANameThatAFieldWouldObscure() {
    // The early checks let java.util.List through; attributing List.of() finds the field instead.
    assertThat(
            variants(
                ImportRelations.SIMPLE_NAMES,
                new Source(
                    "A.java", "class A { Object List = null; Object g = java.util.List.of(); }")))
        .isEmpty();
  }

  @Test
  public void simpleNamesLeaveANameThatAnInheritedMemberClassWouldShadow() {
    // List<String> compiles after the rewrite, but names B.List, so the references differ.
    assertThat(
            variants(
                ImportRelations.SIMPLE_NAMES,
                new Source("B.java", "class B { static class List<T> {} }"),
                new Source("A.java", "class A extends B { java.util.List<String> f; }")))
        .isEmpty();
  }

  @Test
  public void qualifiedNamesQualifyATypeAndItsTypeArgument() {
    assertThat(
            rewritten(
                ImportRelations.QUALIFIED_NAMES,
                """
                import java.util.List;
                class A { List<String> f; }
                """))
        .isEqualTo(
            """
            import java.util.List;
            class A { java.util.List<java.lang.String> f; }
            """);
  }

  @Test
  public void qualifiedNamesPutThePackageBeforeATypeUseAnnotation() {
    assertThat(
            rewritten(
                ImportRelations.QUALIFIED_NAMES,
                """
                import org.jspecify.annotations.Nullable;
                class A { java.util.List<@Nullable Object> f; }
                """))
        .isEqualTo(
            """
            import org.jspecify.annotations.Nullable;
            class A { java.util.List<java.lang.@org.jspecify.annotations.Nullable Object> f; }
            """);
  }

  @Test
  public void qualifiedNamesLeaveATypeAfterAnAnnotationInTheModifiers() {
    // @Nullable is a type-use annotation here, and java.lang.String may not follow it.
    assertThat(
            rewritten(
                ImportRelations.QUALIFIED_NAMES,
                """
                import org.jspecify.annotations.Nullable;
                class A { @Nullable String f; }
                """))
        .isEqualTo(
            """
            import org.jspecify.annotations.Nullable;
            class A { @org.jspecify.annotations.Nullable String f; }
            """);
  }

  @Test
  public void qualifiedNamesLeaveAClassOfTheUnnamedPackage() {
    assertThat(rewritten(ImportRelations.QUALIFIED_NAMES, "class B {} class A { B b; Object o; }"))
        .isEqualTo("class B {} class A { B b; java.lang.Object o; }");
  }

  @Test
  public void qualifiedNamesKeepOnlyVariantsThatAFieldNamedJavaDoesNotObscure() {
    // java.util.List.of() would read the field java; the variant that qualifies Object stays.
    ImmutableList<ImmutableList<Source>> variants =
        variants(
            ImportRelations.QUALIFIED_NAMES,
            new Source(
                "A.java",
                "import java.util.List; class A { Object java = null; Object g = List.of(); }"));
    assertThat(variants.stream().map(v -> v.get(0).text()).toList())
        .containsExactly(
            "import java.util.List; class A { java.lang.Object java = null; java.lang.Object g ="
                + " List.of(); }");
  }

  @Test
  public void castWrapsTheArgumentOfAConstructorUnlessItsTypeIsInferred() {
    assertThat(
            rewritten(
                AttributedRelations.CAST,
                """
                class A {
                  static class Box<T> { Box(T t) {} }
                  A(String s) {}
                  <T> A(T t, int i) {}
                  void f(String s) {
                    new A(s);
                    new Box<String>(s);
                    new Box<>(s);
                    new A(s, 1);
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              static class Box<T> { Box(T t) {} }
              A(String s) {}
              <T> A(T t, int i) {}
              void f(String s) {
                new A((java.lang.String) (s));
                new Box<String>((java.lang.String) (s));
                new Box<>(s);
                new A(s, 1);
              }
            }
            """);
  }

  @Test
  public void castLeavesAnInnerClassOfAGenericClass() {
    assertThat(
            rewritten(
                AttributedRelations.CAST,
                """
                class A {
                  static class O<T> { class I { class J {} } static class N {} }
                  void g(Object o) {}
                  void f(O<String>.I i, O<String>.I.J j, O.N n) {
                    g(i);
                    g(j);
                    g(n);
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              static class O<T> { class I { class J {} } static class N {} }
              void g(Object o) {}
              void f(O<String>.I i, O<String>.I.J j, O.N n) {
                g(i);
                g(j);
                g((A.O.N) (n));
              }
            }
            """);
  }

  @Test
  public void castLeavesACallOfAMethodWithATypeArgumentOrAnArrayInItsSignature() {
    assertThat(
            rewritten(
                AttributedRelations.CAST,
                """
                import java.util.*;
                import java.util.function.Supplier;
                class A {
                  Object top(Supplier<String> s) { return s; }
                  Object array(Object... o) { return 1; }
                  Object plain(Object o) { return o; }
                  Object f(Optional<String> o) { return o.orElseGet(() -> null); }
                  Object f1() { return top(() -> null); }
                  Object f2() { return array(); }
                  Object f3(List<String> l) { return l.get(0); }
                  Object f4(Map<String, String> m) { return m.get(""); }
                  Object f5() { return plain(""); }
                }
                """))
        .isEqualTo(
            """
            import java.util.*;
            import java.util.function.Supplier;
            class A {
              Object top(Supplier<String> s) { return s; }
              Object array(Object... o) { return (int) (1); }
              Object plain(Object o) { return (java.lang.Object) (o); }
              Object f(Optional<String> o) { return o.orElseGet(() -> null); }
              Object f1() { return top(() -> null); }
              Object f2() { return array(); }
              Object f3(List<String> l) { return (java.lang.String) (l.get((int) (0))); }
              Object f4(Map<String, String> m) { return (java.lang.String) (m.get((java.lang.String) (""))); }
              Object f5() { return (java.lang.Object) (plain((java.lang.String) (""))); }
            }
            """);
  }

  @Test
  public void castLeavesAVariableDeclaredWithoutAType() {
    assertThat(
            rewritten(
                AttributedRelations.CAST,
                """
                class A {
                  interface F { String apply(String s); }
                  F implicit = x -> { return x; };
                  F var = (var x) -> { return x; };
                  F local = x -> { var y = x; return y; };
                  F explicit = (String x) -> { return x; };
                }
                """))
        .isEqualTo(
            """
            class A {
              interface F { String apply(String s); }
              F implicit = x -> { return x; };
              F var = (var x) -> { return x; };
              F local = x -> { var y = x; return y; };
              F explicit = (String x) -> { return (java.lang.String) (x); };
            }
            """);
  }

  @Test
  public void castLeavesAClassThatAnotherTypeOfItsNameHides() {
    assertThat(
            rewritten(
                AttributedRelations.CAST,
                """
                class B {}
                class C { static B make() { return new B(); } }
                class Member { interface B {} void g(Object o) {} void f() { g(C.make()); } }
                class Inherited extends Member { void h() { g(C.make()); } }
                class Parameter<B> { void g(Object o) {} void f() { g(C.make()); } }
                class Local { void g(Object o) {} void f() { interface B {} g(C.make()); } }
                class None { void g(Object o) {} void f() { g(C.make()); } }
                """))
        .isEqualTo(
            """
            class B {}
            class C { static B make() { return (B) (new B()); } }
            class Member { interface B {} void g(Object o) {} void f() { g(C.make()); } }
            class Inherited extends Member { void h() { g(C.make()); } }
            class Parameter<B> { void g(Object o) {} void f() { g(C.make()); } }
            class Local { void g(Object o) {} void f() { interface B {} g(C.make()); } }
            class None { void g(Object o) {} void f() { g((B) (C.make())); } }
            """);
  }

  @Test
  public void castLeavesAClassWhoseNameAnImportOrTheClassAroundItTakes() {
    Source other = new Source("p/Conf.java", "package p; public interface Conf {}");
    Source make =
        new Source(
            "W.java",
            """
            class Conf { interface N {} }
            class W { static Conf make() { return null; } static Conf.N nested() { return null; } }
            """);
    String test =
        """
        class V {
          static class K { static class Conf { interface N {} } Object n() { return W.nested(); } }
          Object c() { return W.make(); }
          Object n() { return W.nested(); }
        }
        """;
    assertThat(variants(AttributedRelations.CAST, other, make, new Source("V.java", test)))
        .contains(
            ImmutableList.of(
                other,
                make,
                new Source(
                    "V.java",
                    """
                    class V {
                      static class K { static class Conf { interface N {} } Object n() { return W.nested(); } }
                      Object c() { return (Conf) (W.make()); }
                      Object n() { return (Conf.N) (W.nested()); }
                    }
                    """)));
    assertThat(
            variants(
                AttributedRelations.CAST,
                other,
                make,
                new Source("V.java", "import p.Conf;" + test)))
        .isEmpty();
  }

  @Test
  public void castLeavesAnEnumConstantAndCastsItsArgument() {
    assertThat(rewritten(AttributedRelations.CAST, "enum E { P(\"x\"); E(Object o) {} }"))
        .isEqualTo("enum E { P((java.lang.String) (\"x\")); E(Object o) {} }");
  }

  @Test
  public void aLambdaIsRewrittenOnlyWhenItsInterfaceIsOutsideEveryGenericClass() {
    assertThat(
            rewritten(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                """
                class A {
                  interface F { void run(); }
                  interface G<T> { void run(); }
                  interface S<T> { G<T> get(); }
                  static class B<T> { B(G<T> g) {} }
                  static <T> void two(G<T> g, T t) {}
                  static <T> void nest(S<T> s, T t) {}
                  void f(boolean c) {
                    two((() -> {}), null);
                    two(c ? () -> {} : () -> {}, null);
                    nest(() -> () -> {}, null);
                    new B<String>(() -> {});
                    G<String> g = () -> {};
                    F f = () -> {};
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              interface F { void run(); }
              interface G<T> { void run(); }
              interface S<T> { G<T> get(); }
              static class B<T> { B(G<T> g) {} }
              static <T> void two(G<T> g, T t) {}
              static <T> void nest(S<T> s, T t) {}
              void f(boolean c) {
                two((() -> {}), null);
                two(c ? () -> {} : () -> {}, null);
                nest(() -> () -> {}, null);
                new B<String>(() -> {});
                G<String> g = () -> {};
                F f = new A.F() { @Override public void run() {} };
              }
            }
            """);
  }

  @Test
  public void aLambdaWhoseMethodMentionsATypeVariableStaysALambda() {
    assertThat(
            variants(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                new Source(
                    "A.java",
                    """
                    class A {
                      static class O<T> { class I {} }
                      interface Result<T> { default void other() {} O<T>.I get(); }
                      interface StringResult extends Result<String> {}
                      interface Parameter<T> { void set(O<T>.I i); }
                      interface StringParameter extends Parameter<String> {}
                      interface Bound<T> { void set(Class<? extends T> c); }
                      interface StringBound extends Bound<String> {}
                      interface Throws<X extends Exception> { void run() throws X; }
                      interface Thrown extends Throws<RuntimeException> {}
                      StringResult r = () -> null;
                      StringParameter p = i -> {};
                      StringBound b = c -> {};
                      Thrown t = () -> {};
                    }
                    """)))
        .isEmpty();
  }

  @Test
  public void theDeclarationAnnotationsOfAnInterfaceMethodAreCopiedInFrontOfItsMembers() {
    assertThat(
            rewritten(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                """
                class A {
                  static class O<T> { class I {} }
                  interface F { @javax.annotation.Nullable java.util.List<@org.jspecify.annotations.Nullable String> get(); }
                  interface G { @javax.annotation.CheckForNull Object get(); }
                  interface H { void get(@javax.annotation.Nullable O<String>.I i); }
                  interface J { @org.jspecify.annotations.Nullable Object get(); }
                  F f = () -> null;
                  G g = () -> null;
                  H h = i -> {};
                  J j = () -> null;
                }
                """))
        .isEqualTo(
            """
            class A {
              static class O<T> { class I {} }
              interface F { @javax.annotation.Nullable java.util.List<@org.jspecify.annotations.Nullable String> get(); }
              interface G { @javax.annotation.CheckForNull Object get(); }
              interface H { void get(@javax.annotation.Nullable O<String>.I i); }
              interface J { @org.jspecify.annotations.Nullable Object get(); }
              F f = new A.F() { @Override @javax.annotation.Nullable public java.util.List<java.lang.@org.jspecify.annotations.Nullable String> get() { return null; } };
              G g = new A.G() { @Override @javax.annotation.CheckForNull public java.lang.Object get() { return null; } };
              H h = new A.H() { @Override public void get(@javax.annotation.Nullable A.O<java.lang.String>.I i) {} };
              J j = new A.J() { @Override public java.lang.@org.jspecify.annotations.Nullable Object get() { return null; } };
            }
            """);
  }

  @Test
  public void aLambdaWhoseMethodHasAnAnnotationThatCannotBeCopiedStaysALambda() {
    assertThat(
            variants(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                new Source(
                    "A.java",
                    """
                    import java.lang.annotation.*;
                    class A {
                      @Target({ElementType.METHOD, ElementType.TYPE_USE}) @interface Both {}
                      interface F { @SuppressWarnings("x") void get(); }
                      interface G { @Both Object get(); }
                      F f = () -> {};
                      G g = () -> null;
                    }
                    """)))
        .isEmpty();
  }

  @Test
  public void aLambdaWhoseMethodHasAWildcardInItsSignatureIsRewritten() {
    assertThat(
            rewritten(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                "class A { interface F { String apply(Class<?> c); } F f = c -> c.getName(); }"))
        .isEqualTo(
            "class A { interface F { String apply(Class<?> c); } F f = new A.F() { @Override public"
                + " java.lang.String apply(java.lang.Class<?> c) { return c.getName(); } }; }");
  }

  @Test
  public void aLambdaIsRewrittenOnlyWhenItsExplicitParametersAreOnItsFirstLine() {
    assertThat(
            rewritten(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                """
                class A {
                  interface F { void apply(Object o); }
                  F later = (
                      Object o) -> {};
                  F first = (Object o) ->
                      {};
                  F implicit = (
                      o) -> {};
                }
                """))
        .isEqualTo(
            """
            class A {
              interface F { void apply(Object o); }
              F later = (
                  Object o) -> {};
              F first = new A.F() { @Override public void apply(Object o)\s
            {} };
              F implicit = new A.F() { @Override public void apply(java.lang.Object o)\s
            {} };
            }
            """);
  }

  @Test
  public void splitDeclarationSplitsAtTheEqualsSignOfTheDeclarationAndNotOneInAComment() {
    assertThat(
            rewritten(
                SyntacticRelations.SPLIT_DECLARATION,
                """
                class A {
                  void f(String p, int k) {
                    Object block /* a=b */ = /* a=b */ null;
                    Object line =
                        // a=b
                        null;
                    String beforeSemicolon = p /* trailing; */;
                    String array[] = new String[1];
                    switch (k) { case 1: String inCase = p; default: }
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              void f(String p, int k) {
                Object block /* a=b */ ; block = /* a=b */ null;
                Object line ; line =
                    // a=b
                    null;
                String beforeSemicolon ; beforeSemicolon = p /* trailing; */;
                String array[] ; array = new String[1];
                switch (k) { case 1: String inCase ; inCase = p; default: }
              }
            }
            """);
  }

  @Test
  public void splitDeclarationLeavesAFinalVariableThatMayBeAConstant() {
    assertThat(
            rewritten(
                SyntacticRelations.SPLIT_DECLARATION,
                """
                class A {
                  void f() {
                    final boolean primitive = true;
                    final String string = "";
                    final java.lang.@Nullable String annotated = "";
                    final Object object = "";
                    boolean notFinal = true;
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              void f() {
                final boolean primitive = true;
                final String string = "";
                final java.lang.@Nullable String annotated = "";
                final Object object ; object = "";
                boolean notFinal ; notFinal = true;
              }
            }
            """);
  }

  @Test
  public void splitDeclarationLeavesADeclarationWhoseEqualsSignIsOnALaterLineThanItsName() {
    assertThat(
            rewritten(
                SyntacticRelations.SPLIT_DECLARATION,
                """
                class A {
                  void f() {
                    Object later
                        = null;
                    Object afterComment // a
                        = null;
                    Object
                        same = null;
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              void f() {
                Object later
                    = null;
                Object afterComment // a
                    = null;
                Object
                    same ; same = null;
              }
            }
            """);
  }

  @Test
  public void nullCheckSwapLeavesAComparisonOfNullWithNull() {
    assertThat(
            variants(
                SyntacticRelations.NULL_CHECK_SWAP,
                new Source("A.java", "class A { boolean f() { return null == null; } }")))
        .isEmpty();
  }

  @Test
  public void qualifiedNamesLeaveOnlyTheFirstNameAfterAnAnnotationInTheModifiers() {
    assertThat(
            rewritten(
                ImportRelations.QUALIFIED_NAMES,
                """
                package p;
                import java.util.*;
                import javax.annotation.Nullable;
                class A {
                  class Inner {}
                  @Nullable String plain;
                  @Nullable List<String> generic;
                  @Nullable String[] array;
                  @Nullable String @Use [] annotatedArray;
                  @Nullable A.Inner inner;
                  void f(@Nullable String @Use ... varargs) {}
                }
                @java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE)
                @interface Use {}
                """))
        .isEqualTo(
            """
            package p;
            import java.util.*;
            import javax.annotation.Nullable;
            class A {
              class Inner {}
              @javax.annotation.Nullable String plain;
              @javax.annotation.Nullable List<java.lang.String> generic;
              @javax.annotation.Nullable String[] array;
              @javax.annotation.Nullable String @p.Use [] annotatedArray;
              @javax.annotation.Nullable A.Inner inner;
              void f(@javax.annotation.Nullable String @p.Use ... varargs) {}
            }
            @java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE)
            @interface Use {}
            """);
  }

  @Test
  public void qualifiedNamesLeaveTheConstantsOfAnEnum() {
    assertThat(
            rewritten(
                ImportRelations.QUALIFIED_NAMES,
                """
                package p;
                enum E {
                  A, B(""), C { E e; };
                  E() {}
                  E(String s) {}
                }
                """))
        .isEqualTo(
            """
            package p;
            enum E {
              A, B(""), C { p.E e; };
              E() {}
              E(java.lang.String s) {}
            }
            """);
  }

  @Test
  public void packageNullMarkedLeavesAPackageThatTheOptionsExclude() {
    assertThat(
            Stream.of(
                    "com.uber.lib.unannotated",
                    "com.uber.a.b.unannotated.sub",
                    "com.uber.unannotated",
                    "com.uber.lib.unannotatedToo",
                    "p.unannotated")
                .filter(pkg -> packageNullMarkedClassIn(pkg).isEmpty()))
        .containsExactly("com.uber.lib.unannotated", "com.uber.a.b.unannotated.sub");
  }

  private static ImmutableList<ImmutableList<Source>> packageNullMarkedClassIn(String pkg) {
    return variants(
        SyntacticRelations.PACKAGE_NULL_MARKED,
        new Source(
            pkg.replace('.', '/') + "/A.java", "package " + pkg + ";\n@NullMarked class A {}\n"));
  }

  @Test
  public void parenthesesWrapEachKindOfExpressionButNoElementValueOrArrayInitializer() {
    assertThat(
            rewritten(
                SyntacticRelations.PARENTHESES,
                """
                class A {
                  int x;
                  A(int i) {}
                  @SuppressWarnings(value = "x")
                  int f(boolean b, int i) {
                    if (b) x = i;
                    while (b) x = 1;
                    do { x = 2; } while (b);
                    new A(i);
                    int[] z = {1};
                    return b ? i : 2;
                  }
                  enum E { P(1); E(int i) {} }
                }
                """))
        .isEqualTo(
            """
            class A {
              int x;
              A(int i) {}
              @SuppressWarnings(value = "x")
              int f(boolean b, int i) {
                if ((b)) x = (i);
                while ((b)) x = (1);
                do { x = (2); } while ((b));
                new A((i));
                int[] z = {1};
                return (b ? (i) : (2));
              }
              enum E { P((1)); E(int i) {} }
            }
            """);
  }

  @Test
  public void splitDeclarationLeavesAVarDeclarationAndAnArrayInitializer() {
    assertThat(
            rewritten(
                SyntacticRelations.SPLIT_DECLARATION,
                "class A { void f() { var v = 1; int[] a = {1}; int[] b = new int[] {1}; } }"))
        .isEqualTo(
            "class A { void f() { var v = 1; int[] a = {1}; int[] b ; b = new int[] {1}; } }");
  }

  @Test
  public void packageNullMarkedLeavesASeedOfTwoPackages() {
    assertThat(
            variants(
                SyntacticRelations.PACKAGE_NULL_MARKED,
                new Source("p/A.java", "package p;\n@NullMarked class A {}\n"),
                new Source("q/B.java", "package q;\n@NullMarked class B {}\n")))
        .isEmpty();
  }

  @Test
  public void packageNullMarkedLeavesASeedWithAPackageInfo() {
    assertThat(
            variants(
                SyntacticRelations.PACKAGE_NULL_MARKED,
                new Source("p/A.java", "package p;\n@NullMarked class A {}\n"),
                new Source("p/package-info.java", "package p;\n")))
        .isEmpty();
  }

  @Test
  public void fileOrderReversesTheUnitsOfASeed() {
    Source a = new Source("A.java", "class A {}");
    Source b = new Source("B.java", "class B {}");
    Source c = new Source("C.java", "class C {}");
    assertThat(variants(SyntacticRelations.FILE_ORDER, a, b, c))
        .containsExactly(ImmutableList.of(c, b, a));
  }

  @Test
  public void fileOrderLeavesASeedOfOneUnit() {
    assertThat(variants(SyntacticRelations.FILE_ORDER, new Source("A.java", "class A {}")))
        .isEmpty();
  }

  /** Returns the text of the single unit {@code text} in each variant that makes the changes. */
  private static List<String> changed(String text, Change... changes) {
    Seed seed = new Seed("seed", ImmutableList.of(new Source("A.java", text)));
    return Relation.variants(seed, List.of(changes), 2).stream().map(v -> v.get(0).text()).toList();
  }

  private static Change replace(int start, int end, String replacement) {
    return Change.of(0, new TextEdit(start, end, replacement));
  }

  @Test
  public void variantsWithOneChangeEachFollowTheOneWithAllUpToTheLimit() {
    assertThat(changed("abc", replace(2, 3, "C"), replace(0, 1, "A"), replace(1, 2, "B")))
        .containsExactly("ABC", "Abc", "aBc")
        .inOrder();
  }

  @Test
  public void aChangeInsideTheSpanAnotherReplacesIsDropped() {
    assertThat(changed("abc", replace(1, 2, "B"), replace(0, 3, "xyz"))).containsExactly("xyz");
  }

  @Test
  public void aVariantWithAnotherNumberOfLinesIsDropped() {
    assertThat(changed("abc", replace(1, 1, "\n"), replace(2, 3, "C"))).containsExactly("abC");
  }

  @Test
  public void aChangeWithoutAPositionIsDropped() {
    assertThat(changed("abc", replace(-1, -1, "x"), replace(2, 3, "C"))).containsExactly("abC");
  }

  @Test
  public void aLambdaWhoseMeaningDependsOnWhereItIsStaysALambda() {
    assertThat(
            rewritten(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                """
                class A {
                  interface F { Object get(); }
                  static class B<T> { B(T t, F f) {} }
                  F usesThis = () -> this;
                  F usesSuper = () -> super.hashCode();
                  Object diamond = new B<>("", () -> "");
                  Object explicit = new B<String>("", () -> "");
                }
                """))
        .isEqualTo(
            """
            class A {
              interface F { Object get(); }
              static class B<T> { B(T t, F f) {} }
              F usesThis = () -> this;
              F usesSuper = () -> super.hashCode();
              Object diamond = new B<>("", () -> "");
              Object explicit = new B<String>("", new A.F() { @Override public java.lang.Object get() { return ""; } });
            }
            """);
  }

  @Test
  public void anAnonymousClassDeclaresTheExceptionsOfTheInterfaceMethod() {
    assertThat(
            rewritten(
                AttributedRelations.LAMBDA_TO_ANONYMOUS_CLASS,
                "class A { interface F { void run() throws java.io.IOException; }"
                    + " F f = () -> { throw new java.io.IOException(); }; }"))
        .isEqualTo(
            "class A { interface F { void run() throws java.io.IOException; }"
                + " F f = new A.F() { @Override public void run() throws java.io.IOException"
                + " { throw new java.io.IOException(); } }; }");
  }

  @Test
  public void castWrapsAPrimitiveAndLeavesAGenericTypeAndAnArrayCreation() {
    assertThat(
            rewritten(
                AttributedRelations.CAST,
                """
                class A {
                  int f(int i) { return i; }
                  java.util.List<String> g(java.util.List<String> l) { return l; }
                  int[] h() { return new int[1]; }
                }
                """))
        .isEqualTo(
            """
            class A {
              int f(int i) { return (int) (i); }
              java.util.List<String> g(java.util.List<String> l) { return l; }
              int[] h() { return new int[1]; }
            }
            """);
  }

  @Test
  public void aUnitWhosePathEndsWithThePathOfAnotherIsToldApart() {
    Source unnamed = new Source("A.java", "class A { int f(int i) { return i; } }");
    Source named = new Source("p/A.java", "package p; class A { long g(long l) { return l; } }");
    assertThat(variants(AttributedRelations.CAST, unnamed, named).get(0))
        .containsExactly(
            unnamed.withText("class A { int f(int i) { return (int) (i); } }"),
            named.withText("package p; class A { long g(long l) { return (long) (l); } }"))
        .inOrder();
  }

  @Test
  public void genericIdentityWrapsReceiversArgumentsReturnsInitializersAndAssignedValues() {
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                class A {
                  Object o;
                  int n;
                  static void sink(Object x) {}
                  Object f(A a, Object x, Object y, Object z, Object w, Object r) {
                    sink(x);
                    Object v = y;
                    o = z;
                    w.hashCode();
                    sink(a.n);
                    return r;
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              Object o;
              int n;
              static void sink(Object x) {}
              Object f(A a, Object x, Object y, Object z, Object w, Object r) {
                sink(oracles__.Id__.id__(x));
                Object v = oracles__.Id__.id__(y);
                o = oracles__.Id__.id__(z);
                oracles__.Id__.id__(w).hashCode();
                sink(oracles__.Id__.id__(a).n);
                return oracles__.Id__.id__(r);
              }
            }
            """);
  }

  @Test
  public void genericIdentityAddsTheUnitThatDeclaresTheIdentityMethod() {
    ImmutableList<Source> variant =
        variants(
                AttributedRelations.GENERIC_IDENTITY,
                new Source("A.java", "class A { Object f(Object x) { return x; } }"))
            .get(0);
    assertThat(variant)
        .containsExactly(
            new Source(
                "A.java", "class A { Object f(Object x) { return oracles__.Id__.id__(x); } }"),
            new Source(
                "oracles__/Id__.java",
                """
                package oracles__;
                @org.jspecify.annotations.NullMarked
                public final class Id__ {
                  private Id__() {}
                  public static <X extends @org.jspecify.annotations.Nullable Object> X id__(X x) {
                    return x;
                  }
                }
                """))
        .inOrder();
  }

  @Test
  public void genericIdentityWrapsAReceiverOrAnArgumentOnlyWhereItIsNotReadAgain() {
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                class A {
                  Object o;
                  static void sink(Object x) {}
                  static native Object cur();
                  static native Object at(int i);
                  void again(Object p, Object q, Object[] a) {
                    p.hashCode();
                    p.hashCode();
                    sink((Object) q);
                    sink(q);
                    a[0].hashCode();
                    a[1].hashCode();
                    A.cur().hashCode();
                    cur().hashCode();
                    at(1).hashCode();
                  }
                  void field() {
                    o.hashCode();
                  }
                  void loop(Object p) {
                    while (p != null) {
                      Object v = cur();
                      v.hashCode();
                      p.hashCode();
                      p = v;
                    }
                    while (o == null) {
                      Object w = cur();
                      w.hashCode();
                      w.hashCode();
                    }
                  }
                  void loopVariables(Iterable<Object> all) {
                    for (Object e : all) {
                      if (e == null) { e.hashCode(); }
                    }
                    for (Object i = cur(); i != null; i = cur()) {
                      i.hashCode();
                    }
                  }
                  void nested(Object p, Object q) {
                    p.hashCode();
                    new Object() {
                      void f() {
                        p.hashCode();
                        q.hashCode();
                      }
                    };
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              Object o;
              static void sink(Object x) {}
              static native Object cur();
              static native Object at(int i);
              void again(Object p, Object q, Object[] a) {
                p.hashCode();
                oracles__.Id__.id__(p).hashCode();
                sink((Object) q);
                sink(oracles__.Id__.id__(q));
                a[0].hashCode();
                oracles__.Id__.id__(a[1]).hashCode();
                A.cur().hashCode();
                oracles__.Id__.id__(cur()).hashCode();
                oracles__.Id__.id__(at(1)).hashCode();
              }
              void field() {
                o.hashCode();
              }
              void loop(Object p) {
                while (p != null) {
                  Object v = oracles__.Id__.id__(cur());
                  v.hashCode();
                  p.hashCode();
                  p = oracles__.Id__.id__(v);
                }
                while (o == null) {
                  Object w = oracles__.Id__.id__(cur());
                  w.hashCode();
                  oracles__.Id__.id__(w).hashCode();
                }
              }
              void loopVariables(Iterable<Object> all) {
                for (Object e : all) {
                  if (e == null) { oracles__.Id__.id__(e).hashCode(); }
                }
                for (Object i = oracles__.Id__.id__(cur()); i != null; i = oracles__.Id__.id__(cur())) {
                  i.hashCode();
                }
              }
              void nested(Object p, Object q) {
                p.hashCode();
                new Object() {
                  void f() {
                    oracles__.Id__.id__(p).hashCode();
                    oracles__.Id__.id__(q).hashCode();
                  }
                };
              }
            }
            """);
  }

  @Test
  public void genericIdentityWrapsAValueThatIsReadAgain() {
    // A returned or assigned value teaches NullAway nothing about the expression.
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                class A {
                  Object o;
                  Object f(Object p) {
                    Object v = p;
                    o = p;
                    if (v == p) return p;
                    return o;
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              Object o;
              Object f(Object p) {
                Object v = oracles__.Id__.id__(p);
                o = oracles__.Id__.id__(p);
                if (v == p) return oracles__.Id__.id__(p);
                return oracles__.Id__.id__(o);
              }
            }
            """);
  }

  @Test
  public void genericIdentityLeavesTheReceiverAndTheKeyOfAReadThatYieldsAReference() {
    // NullAway refines m.get(k) and a.o through facts it keys on m, k, and a; a.o is a field.
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                import java.util.Map;
                class A {
                  Object o;
                  void f(Map<String, Object> m, String k, A a) {
                    m.get(k).hashCode();
                    a.o.hashCode();
                  }
                }
                """))
        .isEqualTo(
            """
            import java.util.Map;
            class A {
              Object o;
              void f(Map<String, Object> m, String k, A a) {
                oracles__.Id__.id__(m.get(k)).hashCode();
                a.o.hashCode();
              }
            }
            """);
  }

  @Test
  public void genericIdentityLeavesTheKeysAndTheReceiverThatNullAwayReadsFactsThrough() {
    // NullAway reads Long.valueOf(42) as a constant key, and checks or refines c.item through c.
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                import java.util.Map;
                class A {
                  @interface RequiresNonNull { String value(); }
                  @interface EnsuresNonNull { String value(); }
                  static class C {
                    Object item;
                    @RequiresNonNull("item") void run() {}
                    @EnsuresNonNull("item") void init() {}
                    void plain() {}
                  }
                  static native Object o(Object k);
                  void f(Map<Object, Object> m, C c, C d, C e) {
                    m.put(Long.valueOf(42), e);
                    m.get((Long) Long.valueOf(42)).hashCode();
                    o(Integer.valueOf(7)).hashCode();
                    c.init();
                    d.run();
                    e.plain();
                  }
                }
                """))
        .isEqualTo(
            """
            import java.util.Map;
            class A {
              @interface RequiresNonNull { String value(); }
              @interface EnsuresNonNull { String value(); }
              static class C {
                Object item;
                @RequiresNonNull("item") void run() {}
                @EnsuresNonNull("item") void init() {}
                void plain() {}
              }
              static native Object o(Object k);
              void f(Map<Object, Object> m, C c, C d, C e) {
                m.put(Long.valueOf(42), e);
                oracles__.Id__.id__(m.get((Long) Long.valueOf(42))).hashCode();
                oracles__.Id__.id__(o(Integer.valueOf(7))).hashCode();
                c.init();
                d.run();
                oracles__.Id__.id__(e).plain();
              }
            }
            """);
  }

  @Test
  public void genericIdentityLeavesTheFormsThatNullAwayRecognizes() {
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                import static java.lang.Integer.valueOf;
                import java.util.Map;
                import java.util.stream.Stream;
                class A {
                  static void sink(Object x) {}
                  static native Object castToNonNull(Object x);
                  void stream(Stream<String> s, Stream<String> t) {
                    s.filter(String::isBlank).count();
                    sink(s.filter(String::isEmpty));
                    sink(new Object() {});
                    t.skip(1).count();
                  }
                  void key(Map<Object, Object> m, Object k, Object v) {
                    m.containsKey(k);
                    m.put(k.toString(), v);
                    sink(Map.of(k, 1));
                  }
                  void filter(Stream<String> u, Stream<String> w) {
                    sink(u.filter(x -> x.isBlank()));
                    sink(u.takeWhile(x -> x.isBlank()));
                    sink(w.map(x -> x.isBlank()));
                  }
                  void insideKey(Map<Object, Object> m, String s) {
                    m.containsKey(s.length());
                    sink(s.length());
                  }
                  void castBoxed(int i) {
                    sink((Long) Long.valueOf(i));
                  }
                  void boxed(int i, Object p) {
                    sink(Integer.valueOf(i));
                    sink(valueOf(i));
                    castToNonNull(p);
                  }
                }
                """))
        .isEqualTo(
            """
            import static java.lang.Integer.valueOf;
            import java.util.Map;
            import java.util.stream.Stream;
            class A {
              static void sink(Object x) {}
              static native Object castToNonNull(Object x);
              void stream(Stream<String> s, Stream<String> t) {
                s.filter(String::isBlank).count();
                sink(s.filter(String::isEmpty));
                sink(oracles__.Id__.id__(new Object() {}));
                oracles__.Id__.id__(t.skip(1)).count();
              }
              void key(Map<Object, Object> m, Object k, Object v) {
                m.containsKey(k);
                m.put(k.toString(), oracles__.Id__.id__(v));
                sink(Map.of(oracles__.Id__.id__(k), 1));
              }
              void filter(Stream<String> u, Stream<String> w) {
                sink(u.filter(x -> x.isBlank()));
                sink(u.takeWhile(x -> x.isBlank()));
                sink(w.map(x -> oracles__.Id__.id__(x).isBlank()));
              }
              void insideKey(Map<Object, Object> m, String s) {
                oracles__.Id__.id__(m).containsKey(s.length());
                sink(oracles__.Id__.id__(s).length());
              }
              void castBoxed(int i) {
                sink((Long) Long.valueOf(i));
              }
              void boxed(int i, Object p) {
                sink(Integer.valueOf(i));
                sink(valueOf(i));
                castToNonNull(p);
              }
            }
            """);
  }

  @Test
  public void genericIdentityLeavesPositionsWhereJavaAllowsNoCall() {
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME) @Target(value = ElementType.TYPE) @interface M {}
                interface I { default void foo() {} }
                class D { int n; }
                class A extends D implements I {
                  public void foo() { I.super.foo(); }
                  class In { int g() { return A.super.n; } }
                  int f(Object p) { return p.hashCode(); }
                }
                """))
        .isEqualTo(
            """
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME) @Target(value = ElementType.TYPE) @interface M {}
            interface I { default void foo() {} }
            class D { int n; }
            class A extends D implements I {
              public void foo() { I.super.foo(); }
              class In { int g() { return A.super.n; } }
              int f(Object p) { return oracles__.Id__.id__(p).hashCode(); }
            }
            """);
  }

  @Test
  public void genericIdentityLeavesWhatATryStatementContains() {
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                class A {
                  int n;
                  Object f(Object p, Object q, A a) {
                    Object v = q;
                    try {
                      v = p;
                      a.n = 1;
                      return p;
                    } catch (RuntimeException e) {
                      v.hashCode();
                    }
                    return v;
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              int n;
              Object f(Object p, Object q, A a) {
                Object v = oracles__.Id__.id__(q);
                try {
                  v = p;
                  a.n = 1;
                  return p;
                } catch (RuntimeException e) {
                  v.hashCode();
                }
                return oracles__.Id__.id__(v);
              }
            }
            """);
  }

  @Test
  public void genericIdentityLooksAtTheExpressionInsideParentheses() {
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                class A {
                  static void sink(Object x) {}
                  static void run(Runnable r) {}
                  void f(Object p, String s, String t, boolean b, int i) {
                    sink(switch (i) { case 0 -> s; default -> p; });
                    sink((b ? s : t));
                    run((() -> {}));
                    sink((p));
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              static void sink(Object x) {}
              static void run(Runnable r) {}
              void f(Object p, String s, String t, boolean b, int i) {
                sink(switch (i) { case 0 -> s; default -> p; });
                sink((b ? s : t));
                run((() -> {}));
                sink(oracles__.Id__.id__((p)));
              }
            }
            """);
  }

  @Test
  public void genericIdentityWrapsAGenericCallOnlyWithWrittenTypeArguments() {
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                class A {
                  static void sink(Object x) {}
                  static native <T> T make();
                  void f() {
                    sink(make());
                    sink(A.<String>make());
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              static void sink(Object x) {}
              static native <T> T make();
              void f() {
                sink(make());
                sink(oracles__.Id__.id__(A.<String>make()));
              }
            }
            """);
  }

  @Test
  public void genericIdentityWrapsConstructorArgumentsAndLeavesEnumConstantsAndStaticFields() {
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                class A {
                  static int n;
                  int m;
                  A(Object x) {}
                  enum E { P, Q { } }
                  int f(Object q, A a, A c) {
                    new A(q);
                    return c.n + a.m;
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              static int n;
              int m;
              A(Object x) {}
              enum E { P, Q { } }
              int f(Object q, A a, A c) {
                new A(oracles__.Id__.id__(q));
                return c.n + oracles__.Id__.id__(a).m;
              }
            }
            """);
  }

  @Test
  public void genericIdentityLeavesConstantsAndExpressionsWithoutAStandaloneReferenceType() {
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                import java.util.ArrayList;
                import java.util.List;
                class A {
                  static final String C = "c";
                  static void sink(Object x) {}
                  static void run(Runnable r) {}
                  void f(Integer boxed, int i, boolean b, String s, String t) {
                    sink(i);
                    sink(C);
                    sink(null);
                    run(() -> {});
                    run(this::hashCode);
                    sink(b ? s : t);
                    List<String> l = List.of();
                    List<String> m = new ArrayList<>();
                    String[] a = {"a"};
                    sink(boxed);
                  }
                }
                """))
        .isEqualTo(
            """
            import java.util.ArrayList;
            import java.util.List;
            class A {
              static final String C = "c";
              static void sink(Object x) {}
              static void run(Runnable r) {}
              void f(Integer boxed, int i, boolean b, String s, String t) {
                sink(i);
                sink(C);
                sink(null);
                run(() -> {});
                run(this::hashCode);
                sink(b ? s : t);
                List<String> l = List.of();
                List<String> m = new ArrayList<>();
                String[] a = {"a"};
                sink(oracles__.Id__.id__(boxed));
              }
            }
            """);
  }

  @Test
  public void genericIdentityLeavesThisSuperAndTypeNames() {
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                class A {
                  int n;
                  class B { Object outer() { return A.this; } }
                  int f(A a, A b, A c, String s) {
                    Object v = this;
                    v = A.class;
                    v = (Object) null;
                    a.n = 1;
                    b.n += 1;
                    c.n++;
                    super.notify();
                    ((Object) this).notify();
                    return this.hashCode() + Integer.parseInt(s);
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              int n;
              class B { Object outer() { return A.this; } }
              int f(A a, A b, A c, String s) {
                Object v = this;
                v = A.class;
                v = oracles__.Id__.id__((Object) null);
                oracles__.Id__.id__(a).n = 1;
                oracles__.Id__.id__(b).n += 1;
                oracles__.Id__.id__(c).n++;
                super.notify();
                ((Object) this).notify();
                return this.hashCode() + Integer.parseInt(oracles__.Id__.id__(s));
              }
            }
            """);
  }

  @Test
  public void genericIdentityLeavesAnExpressionThatSpansSeveralLines() {
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                class A {
                  static void sink(Object x) {}
                  void f(String s, String t) {
                    sink(s
                        .trim());
                    sink(t);
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              static void sink(Object x) {}
              void f(String s, String t) {
                sink(s
                    .trim());
                sink(oracles__.Id__.id__(t));
              }
            }
            """);
  }

  @Test
  public void genericIdentityWrapsAValueOnlyOnTheLineOfItsStatementOrVariable() {
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                class A {
                  @Deprecated
                  Object sameLine = new Object();
                  Object nextLine =
                      new Object();
                  Object assign(Object p, Object q, Object r, Object[] a) {
                    sameLine = p;
                    nextLine =
                        q;
                    a[0] =
                        q;
                    a
                        [1] = r;
                    return p;
                  }
                  Object returned(Object p) {
                    return
                        p;
                  }
                  void argument(Object p) {
                    argument(
                        p);
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              @Deprecated
              Object sameLine = oracles__.Id__.id__(new Object());
              Object nextLine =
                  new Object();
              Object assign(Object p, Object q, Object r, Object[] a) {
                sameLine = oracles__.Id__.id__(p);
                nextLine =
                    q;
                a[0] =
                    q;
                a
                    [1] = oracles__.Id__.id__(r);
                return oracles__.Id__.id__(p);
              }
              Object returned(Object p) {
                return
                    p;
              }
              void argument(Object p) {
                argument(
                    oracles__.Id__.id__(p));
              }
            }
            """);
  }

  @Test
  public void genericIdentityWrapsAnInitializerOrAssignedValueOnlyForAReferenceVariable() {
    assertThat(
            rewritten(
                AttributedRelations.GENERIC_IDENTITY,
                """
                class A {
                  Integer boxed;
                  void f(Integer p, long[] a) {
                    int i = p;
                    Integer j = p;
                    i = p;
                    a[0] = p;
                    boxed = p;
                  }
                }
                """))
        .isEqualTo(
            """
            class A {
              Integer boxed;
              void f(Integer p, long[] a) {
                int i = p;
                Integer j = oracles__.Id__.id__(p);
                i = p;
                a[0] = p;
                boxed = oracles__.Id__.id__(p);
              }
            }
            """);
  }

  @Test
  public void genericIdentityAppliesOnlyWhereNullAwayRunsInJSpecifyMode() {
    assertThat(
            OracleRunner.CONFIGS.entrySet().stream()
                .filter(e -> AttributedRelations.GENERIC_IDENTITY.appliesUnder(e.getValue()))
                .map(Map.Entry::getKey)
                .toList())
        .containsExactly("jspecify", "jspecify-nullmarked", "jspecify-experimental");
  }

  @Test
  public void genericIdentityComparesLinesAndNamesTheSideThatLostOrGainedAWarning() {
    Relation relation = AttributedRelations.GENERIC_IDENTITY;
    assertThat(relation.comparesLinesOnly()).isTrue();
    assertThat(relation.sideMeaning("left")).isEqualTo("lost through the generic call");
    assertThat(relation.sideMeaning("right")).isEqualTo("added by the generic call");
  }
}
