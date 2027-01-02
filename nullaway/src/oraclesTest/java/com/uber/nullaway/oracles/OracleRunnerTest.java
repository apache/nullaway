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
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.uber.nullaway.oracles.AnnotationMutator.Variant;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.Test;

/**
 * The mutants of a seed depend on the seed's name, the configuration, and the run's random seed
 * alone, so a test added before a seed leaves that seed's mutants as they were. They draw on the
 * candidates of the mutators the run names, and a generated program runs under its own
 * configuration. The families of the growth oracle are not seeds.
 */
public class OracleRunnerTest {

  /** Returns a seed with a dozen candidate mutations, so that two random draws rarely agree. */
  private static Seed seed(String name) {
    return new Seed(
        name,
        ImmutableList.of(
            new Source(
                "com/uber/A.java",
                """
                package com.uber;
                class A {
                  java.util.List<String> f;
                  Object g(String a, Object[] b, java.util.Map<String, Object> c) { return a; }
                }
                """)));
  }

  private static ImmutableList<Variant> mutants(Seed seed, long randomSeed) {
    return OracleRunner.mutants(seed, AnnotationMutator.candidates(seed), "legacy", randomSeed, 3);
  }

  @Test
  public void aSeedGetsTheSameMutantsWhetherOrNotAnotherSeedRanBeforeIt() {
    ImmutableList<Variant> alone = mutants(seed("B.java#b"), 1);
    ImmutableList<Variant> unused = mutants(seed("A.java#a"), 1);
    assertThat(mutants(seed("B.java#b"), 1)).isEqualTo(alone);
  }

  @Test
  public void anotherRandomSeedGivesTheSeedOtherMutants() {
    assertThat(mutants(seed("B.java#b"), 2)).isNotEqualTo(mutants(seed("B.java#b"), 1));
  }

  @Test
  public void anotherSeedNameGivesOtherMutants() {
    assertThat(mutants(seed("A.java#a"), 1)).isNotEqualTo(mutants(seed("B.java#b"), 1));
  }

  @Test
  public void anotherConfigurationGivesTheSeedOtherMutants() {
    Seed seed = seed("B.java#b");
    assertThat(OracleRunner.mutants(seed, AnnotationMutator.candidates(seed), "jspecify", 1, 3))
        .isNotEqualTo(mutants(seed, 1));
  }

  /** Returns a runner whose mutants draw on the candidates of {@code mutators}. */
  private static OracleRunner runner(String... mutators) {
    return new OracleRunner(
        KnownFindings.parse(List.of()),
        new Compiler(),
        OracleRunner.RUN_TIMEOUT,
        List.of(mutators));
  }

  @Test
  public void eachMutatorAddsItsCandidates() {
    Seed seed = seed("A.java#a");
    assertThat(runner("annotation").candidates(seed))
        .containsExactlyElementsIn(AnnotationMutator.candidates(seed));
    assertThat(runner("type").candidates(seed))
        .containsExactlyElementsIn(TypeMutator.candidates(seed));
    assertThat(runner("annotation", "type").candidates(seed))
        .hasSize(AnnotationMutator.candidates(seed).size() + TypeMutator.candidates(seed).size());
  }

  @Test
  public void anUnknownMutatorIsRejected() {
    assertThrows(IllegalArgumentException.class, () -> runner("annotation", "syntax"));
  }

  @Test
  public void aGeneratedProgramRunsUnderTheConfigurationOfItsRow() throws IOException {
    CombinationGenerator.Row row = CombinationGenerator.generate(1).get(0);
    OracleRunner.Input input =
        OracleRunner.inputs(List.of("generated"), List.of(1L), Path.of("")).seeds().get(0);
    assertThat(input.config()).isEqualTo(row.config());
    assertThat(input.seed().sources()).containsExactly(row.source());
  }

  @Test
  public void theBoundGraphsSourceAddsEveryFamilyAndNoSeed() throws IOException {
    OracleRunner.Selection selection =
        OracleRunner.inputs(List.of("bound-graphs"), List.of(1L), Path.of(""));
    assertThat(selection.seeds()).isEmpty();
    assertThat(selection.growth())
        .isEqualTo(
            new OracleRunner.GrowthSelection(
                BoundGraphGenerator.families(), OracleRunner.GROWTH_CONFIGS));
  }

  @Test
  public void anotherSourceAddsNoFamily() throws IOException {
    assertThat(OracleRunner.inputs(List.of("generated"), List.of(1L), Path.of("")).growth())
        .isNull();
  }

  @Test
  public void anUnknownSeedSourceIsRejected() {
    List<String> sources = List.of("generated", "tests-and-more");
    List<Long> generatorSeeds = List.of(1L);
    Path module = Path.of("");
    assertThrows(
        IllegalArgumentException.class, () -> OracleRunner.inputs(sources, generatorSeeds, module));
  }
}
