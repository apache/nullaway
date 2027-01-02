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

import com.google.common.base.Throwables;
import com.google.common.base.Ticker;
import com.google.common.collect.HashMultiset;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Multiset;
import com.google.common.collect.Multisets;
import com.google.common.hash.Hashing;
import com.uber.nullaway.oracles.AnnotationMutator.Mutation;
import com.uber.nullaway.oracles.AnnotationMutator.Variant;
import com.uber.nullaway.oracles.Compiler.Outcome;
import com.uber.nullaway.oracles.Compiler.Status;
import com.uber.nullaway.oracles.Compiler.Warning;
import com.uber.nullaway.oracles.KnownFindings.Verdict;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Runs NullAway over seeds taken from its own tests and over variants of them, and reports where
 * one of three oracles fails.
 *
 * <ul>
 *   <li><b>Crash.</b> NullAway must not throw on any source javac accepts. Inputs are the seeds and
 *       variants of them by the chosen mutators: {@link AnnotationMutator}, and with {@code
 *       --mutators annotation,type} also {@link TypeMutator}. Mutants change what the code means
 *       and feed only the crash oracle, never the metamorphic pairs.
 *   <li><b>Metamorphic pairs.</b> Two compilations that differ only in a way Java gives no meaning
 *       must yield the same NullAway warnings. The pairs are a seed against each {@link Relation}
 *       rewrite of it, and one unit compiled with the rest of its seed as source against the same
 *       unit compiled with the rest as class files. Warnings compare by unit, line, and message,
 *       with the parts of the message a rewrite may change masked out.
 *   <li><b>Growth.</b> The time of one NullAway run must grow slowly with the size of its input.
 *       Inputs are the families of {@link BoundGraphGenerator}, each compiled at increasing depths
 *       under each of {@link #GROWTH_CONFIGS} that the run selects, by {@link GrowthOracle}, which
 *       stops a family at the first slow run.
 * </ul>
 *
 * <p>A crash is deduplicated by its {@link CrashSignature}, and the reproduction kept is the
 * smallest seen. A divergence is grouped by relation, seed, side, and message template, the key
 * {@link KnownFindings} matches. A growth finding is reported per configuration and family, and
 * {@link KnownFindings} matches it by its family alone. Each crash signature, divergence group, and
 * growth finding is new unless {@value #KNOWN} lists it. The run writes {@code report.md}, a
 * shorter {@code summary.md}, the new findings as {@code new-findings.tsv} lines to triage into
 * {@value #KNOWN}, and one directory per finding with the sources that reproduce it under {@value
 * #OUT}.
 *
 * <p>A seed counts as checked if it compiles under at least one of its configurations. A growth
 * family counts as checked if, under each of its configurations, either a run was slow or every
 * depth ran fast: a family with a run that crashes was not measured. The report lists the seeds and
 * the families that were not checked, with the reason. The run exits with status 1, and the report
 * gives the reason, if
 *
 * <ul>
 *   <li>it saw a new crash signature or a new growth finding;
 *   <li>the arguments select a seed, and it checked none;
 *   <li>the arguments select a growth family, and it checked none;
 *   <li>a NullAway run took longer than {@link #RUN_TIMEOUT};
 *   <li>plain javac rejects the program of a growth family, a defect of the generator;
 *   <li>the harness threw on a seed or a family, in a relation or a mutator included.
 * </ul>
 *
 * <p>A new divergence never fails the run, since telling a NullAway defect from an artifact of the
 * rewrite takes a person.
 *
 * <p>A NullAway run that takes longer than {@link #RUN_TIMEOUT} ends the run: the report is
 * written, and the run exits with status 1. The compiling thread cannot be stopped and still holds
 * the compiler, so no other seed or family is checked after it. If plain javac compiles the same
 * sources within that time, the timeout is recorded as a crash whose stack trace is that of the
 * compiling thread.
 *
 * <p>The working directory is the {@code nullaway} module. Arguments, all optional: {@code
 * --configs <comma-separated names from CONFIGS>} (default all), {@code --relations
 * <comma-separated relation names, bytecode, or none>} (default all), {@code --mutants <variants
 * per seed and configuration>} (default 3), {@code --mutators <comma-separated names: annotation,
 * type>} (default {@code annotation}), {@code --seeds <comma-separated sources>} (default {@code
 * tests}), {@code --generator-seeds <comma-separated longs>} (default 1), {@code --limit <seeds>},
 * {@code --filter <substring of the seed or family name>}, {@code --max-minutes <wall-clock
 * budget>} (default 60), and {@code --random-seed <long>} (default 1), which picks the mutants. An
 * argument that is malformed, out of range, or repeated, and arguments that select neither a seed
 * nor a family, end the run before it checks anything. {@code --limit} does not apply to families.
 *
 * <p>A seed source is {@code tests}, the {@code addSourceLines} chains of the NullAway tests;
 * {@code generated}, the programs of {@link CombinationGenerator#generate(long)}, one covering
 * array per generator seed, each program run only under its own configuration; {@code
 * samples:<dir>}, a directory laid out as the JSpecify samples are; {@code files:<dir>}, every Java
 * file under a directory as one seed, such as the javac tests; {@code files-marked:<dir>}, the same
 * with a null-marked variant of each file; or {@code bound-graphs}, the families the growth oracle
 * checks after all seeds.
 */
public final class OracleRunner {

  /** Value of {@code UnannotatedSubPackages} in the configurations that set it. */
  static final String UNANNOTATED_SUB_PACKAGES = "com.uber.[a-zA-Z0-9.]+.unannotated";

  /** NullAway options for each configuration a seed runs under, keyed by a name for the report. */
  static final ImmutableMap<String, ImmutableList<String>> CONFIGS =
      ImmutableMap.of(
          "legacy",
          ImmutableList.of(
              "-XepOpt:NullAway:AnnotatedPackages=com.uber",
              "-XepOpt:NullAway:UnannotatedSubPackages=" + UNANNOTATED_SUB_PACKAGES),
          "jspecify",
          ImmutableList.of(
              "-XepOpt:NullAway:AnnotatedPackages=com.uber",
              "-XepOpt:NullAway:UnannotatedSubPackages=" + UNANNOTATED_SUB_PACKAGES,
              "-XepOpt:NullAway:JSpecifyMode=true"),
          "jspecify-nullmarked",
          ImmutableList.of(
              "-XepOpt:NullAway:OnlyNullMarked=true", "-XepOpt:NullAway:JSpecifyMode=true"),
          "jspecify-experimental",
          ImmutableList.of(
              "-XepOpt:NullAway:OnlyNullMarked=true",
              "-XepOpt:NullAway:JSpecifyMode=true",
              "-XepOpt:NullAway:JSpecifyExperimental=true"));

  /**
   * The configurations the growth oracle compiles each family under, where {@code --configs}
   * selects them: JSpecify mode on code that {@code @NullMarked} marks, without and with the
   * experimental checks. {@code legacy} does not check generics, and {@code jspecify} sets {@code
   * AnnotatedPackages=com.uber}, which marks the interfaces {@link BoundGraphGenerator} leaves
   * unmarked.
   */
  static final ImmutableList<String> GROWTH_CONFIGS =
      ImmutableList.of("jspecify-nullmarked", "jspecify-experimental");

  /** The seed source that selects the families of the growth oracle. */
  private static final String BOUND_GRAPHS = "bound-graphs";

  /** The kind of the run that warms up the JVM, whose time the growth oracle ignores. */
  private static final String WARM_UP = "bound-graphs warm-up";

  /** The test sources seeds come from, relative to the working directory. */
  private static final String TESTS = "src/test/java";

  /** The output directory, relative to the working directory; a run replaces its contents. */
  private static final String OUT = "build/oracles";

  /**
   * The triaged findings, relative to the working directory, in the {@link KnownFindings} format.
   */
  private static final String KNOWN = "src/oracles/known-findings.tsv";

  /**
   * The longest one NullAway run may take. It is well under the time the workflow leaves between
   * the run's {@code --max-minutes} budget and the job timeout, so a run that hangs at the end of
   * the budget still leaves time to write the report.
   */
  static final Duration RUN_TIMEOUT = Duration.ofMinutes(5);

  /** The most mutations one variant carries. */
  private static final int MAX_MUTATIONS = 3;

  private static final ImmutableSet<String> OPTIONS =
      ImmutableSet.of(
          "--configs",
          "--relations",
          "--mutants",
          "--limit",
          "--filter",
          "--max-minutes",
          "--random-seed",
          "--seeds",
          "--generator-seeds",
          "--mutators");

  /** The mutators {@code --mutators} may name. */
  private static final ImmutableSet<String> MUTATORS = ImmutableSet.of("annotation", "type");

  /** The {@code (line N)} NullAway puts after a field it names. */
  private static final Pattern LINE_REFERENCE = Pattern.compile("\\(line \\d+\\)");

  /**
   * The overridden method a parameter warning names. NullAway calls it a functional interface
   * method for a lambda and a superclass method for a class, and prints its signature differently.
   */
  private static final Pattern OVERRIDDEN =
      Pattern.compile("parameter in (?:functional interface|superclass) method .*? is @");

  /**
   * The source of an expression NullAway quotes. It may hold apostrophes, so the quote ends at the
   * words the message continues with, or at the end of a message whose first line was cut.
   */
  private static final Pattern QUOTED_SOURCE =
      Pattern.compile(
          "(expression|parameter) '(?:.*'(?= is @Nullable| where @NonNull| to CastToNonNull)|.*$)");

  /**
   * A span NullAway quotes, such as an expression or a field name. A multi-line expression is cut
   * at the end of the first line, which {@link Warning#message()} keeps, so the closing quote may
   * be missing. A possessive, such as in {@code method <T>f()'s type variable T}, opens no span.
   */
  private static final Pattern QUOTED = Pattern.compile("(?!(?<=[\\w)])'s )'[^']*(?:'|$)");

  /** The metamorphic relations, besides compiling one unit against the others' class files. */
  private static final ImmutableList<Relation> RELATIONS =
      ImmutableList.<Relation>builder()
          .addAll(SyntacticRelations.all())
          .addAll(AttributedRelations.all())
          .addAll(ImportRelations.all())
          .build();

  /** The name of the relation that compiles one unit against the others' class files. */
  private static final String BYTECODE = "bytecode";

  private static final Pattern SOURCE_RETENTION =
      Pattern.compile("@(?:[\\w.]+\\.)?Retention\\s*\\([^)]*\\bSOURCE\\s*\\)");

  /** The value of {@code --seeds} that selects the programs of {@link CombinationGenerator}. */
  private static final String GENERATED = "generated";

  private static final String SEPARATOR = " | ";

  /** The counter suffix for a relation or a mutator that threw on a seed. */
  private static final String REWRITE_FAILED = "rewrite failed";

  private final Compiler compiler;
  private final KnownFindings known;
  private final Map<String, Crash> crashes = new TreeMap<>();
  private final List<Divergence> divergences = new ArrayList<>();

  /**
   * How the check of each growth family ended, by configuration. It has every family whose check
   * began, in that order; a configuration is missing where its check did not end.
   */
  private final Map<BoundGraphGenerator.Family, Map<String, GrowthOracle.Result>> growth =
      new LinkedHashMap<>();

  private final Map<GroupKey, Group> groups = new TreeMap<>();
  private final Map<String, Integer> counters = new TreeMap<>();

  /**
   * Wall-clock milliseconds by kind of work: NullAway runs by the kind of input, rewrites, and the
   * javac runs that compile the libraries of {@code bytecode}.
   */
  private final Map<String, Long> millis = new TreeMap<>();

  private final Duration runTimeout;

  /** The names of the mutators whose candidates the crash oracle draws mutants from. */
  private final ImmutableList<String> mutators;

  /**
   * Runs NullAway on one thread at a time. The thread ends when no run is left, so a runner needs
   * no shutdown, and it is a daemon, so a run it never finishes does not keep the JVM alive.
   */
  private final ExecutorService runs;

  /** The last thread of {@link #runs}; volatile, since a thread that ends may start the next. */
  private volatile @Nullable Thread runThread;

  private final Wait wait;

  /** The source of the time a NullAway run takes. */
  private final Ticker ticker;

  /** Which compilation took longer than the timeout and ended the run, or null. */
  private @Nullable String timedOut;

  /** How many seeds compiled under at least one of their configurations. */
  private int checked;

  /** The first line of javac's first error for each seed that compiled under no configuration. */
  private final Map<String, String> uncompilable = new LinkedHashMap<>();

  /** What the harness threw, for each seed or growth family it threw on. */
  private final Map<String, Throwable> harnessFailures = new LinkedHashMap<>();

  /** Waits for a compilation that runs on another thread. */
  @FunctionalInterface
  interface Wait {
    /**
     * Returns once {@code compilation} is done.
     *
     * @throws TimeoutException if it takes too long
     */
    void await(Future<?> compilation)
        throws InterruptedException, ExecutionException, TimeoutException;
  }

  /**
   * Thrown by {@link #check} and by the check of a growth family once a NullAway run took longer
   * than the timeout.
   */
  static final class RunTimedOutException extends RuntimeException {
    RunTimedOutException(String message, TimeoutException cause) {
      super(message, cause);
    }
  }

  /**
   * The smallest reproduction seen for one crash signature.
   *
   * @param signature the {@link CrashSignature}
   * @param config the configuration the reproduction ran under
   * @param origin the seed name, plus the mutations or the relation that produced the input; or the
   *     name of a growth family and the depth of the program
   * @param sources the input
   * @param detail the stack trace
   * @param occurrences how many NullAway runs crashed with this signature
   */
  private record Crash(
      String signature,
      String config,
      String origin,
      ImmutableList<Source> sources,
      String detail,
      int occurrences) {}

  /**
   * Two compilations of one metamorphic pair that NullAway reported differently.
   *
   * @param directory the name of the directory the report writes it to, such as {@code cast-12}
   * @param relation which pair
   * @param config the configuration both ran under
   * @param seed the seed name
   * @param left the first compilation's sources: the seed
   * @param right the second compilation's sources: the rewrite, or for {@code bytecode} the one
   *     unit that was compiled against the class files of the others in {@code left}
   * @param onlyLeft warning keys only the first compilation reported
   * @param onlyRight warning keys only the second compilation reported
   */
  private record Divergence(
      String directory,
      String relation,
      String config,
      String seed,
      ImmutableList<Source> left,
      ImmutableList<Source> right,
      ImmutableList<String> onlyLeft,
      ImmutableList<String> onlyRight) {}

  /**
   * The key {@link KnownFindings#divergence} matches.
   *
   * @param relation the relation name
   * @param seed the seed name
   * @param side {@code left} if only the seed reported the warning, {@code right} if only the
   *     rewrite did
   * @param template the warning message, masked as {@link #keys} masks it
   */
  private record GroupKey(String relation, String seed, String side, String template)
      implements Comparable<GroupKey> {
    private static final Comparator<GroupKey> ORDER =
        Comparator.comparing(GroupKey::relation)
            .thenComparing(GroupKey::seed)
            .thenComparing(GroupKey::side)
            .thenComparing(GroupKey::template);

    @Override
    public int compareTo(GroupKey other) {
      return ORDER.compare(this, other);
    }
  }

  /**
   * The divergences that share one {@link GroupKey}.
   *
   * @param verdict the known verdict, or null for a new group
   * @param configs the configurations it diverged under
   * @param example the directory of the first divergence in the group
   */
  private record Group(@Nullable Verdict verdict, Set<String> configs, String example) {}

  /**
   * Creates a runner that compares its findings with {@code known} and compiles with {@code
   * compiler}.
   */
  OracleRunner(KnownFindings known, Compiler compiler) {
    this(known, compiler, RUN_TIMEOUT);
  }

  /** Creates a runner whose NullAway runs may take up to {@code runTimeout} each. */
  OracleRunner(KnownFindings known, Compiler compiler, Duration runTimeout) {
    this(known, compiler, runTimeout, ImmutableList.of("annotation"));
  }

  /**
   * Creates a runner whose mutants draw on the candidates of {@code mutators}, names from {@link
   * #MUTATORS}.
   */
  OracleRunner(KnownFindings known, Compiler compiler, Duration runTimeout, List<String> mutators) {
    this(known, compiler, runTimeout, mutators, atMost(runTimeout));
  }

  /** Returns a wait that lets a compilation take up to {@code timeout}. */
  private static Wait atMost(Duration timeout) {
    return compilation -> compilation.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
  }

  /**
   * Creates a runner that waits for each compilation with {@code wait}.
   *
   * @param runTimeout the time {@code wait} allows, for the messages about a timeout
   */
  OracleRunner(
      KnownFindings known,
      Compiler compiler,
      Duration runTimeout,
      List<String> mutators,
      Wait wait) {
    this(known, compiler, runTimeout, mutators, wait, Ticker.systemTicker());
  }

  /**
   * Creates a runner that waits for each compilation with {@code wait} and takes the time of a
   * NullAway run from {@code ticker}.
   *
   * @param runTimeout the time {@code wait} allows, for the messages about a timeout
   */
  OracleRunner(
      KnownFindings known,
      Compiler compiler,
      Duration runTimeout,
      List<String> mutators,
      Wait wait,
      Ticker ticker) {
    for (String mutator : mutators) {
      if (!MUTATORS.contains(mutator)) {
        throw new IllegalArgumentException("Unknown mutator '" + mutator + "'; known: " + MUTATORS);
      }
    }
    this.known = known;
    this.compiler = compiler;
    this.runTimeout = runTimeout;
    this.mutators = ImmutableList.copyOf(mutators);
    this.wait = wait;
    this.ticker = ticker;
    this.runs =
        new ThreadPoolExecutor(
            /* corePoolSize= */ 0,
            /* maximumPoolSize= */ 1,
            /* keepAliveTime= */ 0,
            TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(),
            r -> {
              Thread thread = new Thread(r, "nullaway-oracles-run");
              thread.setDaemon(true);
              runThread = thread;
              return thread;
            });
  }

  /**
   * Runs the oracles with the arguments the class comment lists, and exits with status 1 if the run
   * fails.
   */
  public static void main(String[] argv) throws IOException {
    if (!run(argv, Path.of(""), new Compiler(), RUN_TIMEOUT, Clock.systemUTC())) {
      System.exit(1);
    }
  }

  /** Like the overload with a {@link Ticker}, with the time of each NullAway run as it is. */
  static boolean run(
      String[] argv, Path module, Compiler compiler, Duration runTimeout, Clock clock)
      throws IOException {
    return run(argv, module, compiler, runTimeout, clock, Ticker.systemTicker());
  }

  /**
   * Runs the oracles and writes the report.
   *
   * @param argv the arguments the class comment lists
   * @param module the directory the class comment calls the working directory
   * @param runTimeout the longest one NullAway run may take
   * @param clock the clock the time budget is measured with
   * @param ticker the source of the time a NullAway run takes, which the growth oracle judges
   * @return whether the run passed
   * @throws IllegalArgumentException if an argument is invalid, or if the arguments select neither
   *     a seed nor a family
   */
  static boolean run(
      String[] argv,
      Path module,
      Compiler compiler,
      Duration runTimeout,
      Clock clock,
      Ticker ticker)
      throws IOException {
    Arguments args = Arguments.parse(argv);
    OracleRunner runner =
        new OracleRunner(
            KnownFindings.read(module.resolve(KNOWN)),
            compiler,
            runTimeout,
            args.mutators(),
            atMost(runTimeout),
            ticker);
    Selection selection = select(args, module);
    GrowthSelection families = selection.growth();
    System.out.println(
        "JDK "
            + Runtime.version()
            + ", "
            + selection.seeds().size()
            + " seeds"
            + (families == null ? "" : ", " + families.families().size() + " growth families"));
    System.out.println(selection.arguments());
    Instant started = clock.instant();
    Instant deadline = started.plus(args.budget());
    int done = 0;
    for (Input input : selection.seeds()) {
      if (clock.instant().isAfter(deadline)) {
        System.out.println("Stopped at the time budget after " + done + " seeds");
        break;
      }
      String config = input.config();
      try {
        runner.check(
            input.seed(),
            config == null ? args.configs() : List.of(config),
            args.relations(),
            args.bytecode(),
            args.randomSeed(),
            args.mutants());
      } catch (RunTimedOutException e) {
        System.out.println(e.getMessage());
        break;
      } catch (RuntimeException | Error e) {
        // A defect of the harness, not of NullAway: the run goes on with the next seed and fails.
        runner.harnessFailures.put(input.seed().name(), e);
        System.err.println("Checking " + input.seed().name() + " failed:");
        e.printStackTrace();
      }
      if (++done % 25 == 0) {
        System.out.println(
            done
                + "/"
                + selection.seeds().size()
                + ", crash signatures: "
                + runner.crashes.size()
                + ", divergences: "
                + runner.divergences.size());
      }
    }
    if (families != null) {
      runner.checkGrowth(families, BoundGraphGenerator.Family::source, deadline, clock);
    }
    Path out = module.resolve(OUT);
    String summary =
        runner.writeReport(out, done, selection, Duration.between(started, clock.instant()));
    System.out.println(summary);
    System.out.println("Report: " + out.toAbsolutePath().resolve("report.md"));
    return !runner.failed(selection);
  }

  /**
   * The values of the arguments the class comment lists, defaults included.
   *
   * @param relations the relations to check, apart from {@code bytecode}
   * @param bytecode whether to check the relation {@code bytecode}
   * @param sources the values of {@code --seeds}
   */
  private record Arguments(
      ImmutableList<String> configs,
      ImmutableList<Relation> relations,
      boolean bytecode,
      int mutants,
      ImmutableList<String> mutators,
      ImmutableList<String> sources,
      ImmutableList<Long> generatorSeeds,
      int limit,
      String filter,
      Duration budget,
      long randomSeed) {

    /**
     * Parses {@code argv}, which alternates option names from {@link #OPTIONS} and values.
     *
     * @throws IllegalArgumentException naming the option and its value, if one is invalid
     */
    static Arguments parse(String[] argv) {
      if (argv.length % 2 != 0) {
        throw new IllegalArgumentException("Every option takes a value: " + List.of(argv));
      }
      Map<String, String> args = new LinkedHashMap<>();
      for (int i = 0; i < argv.length; i += 2) {
        if (!OPTIONS.contains(argv[i])) {
          throw new IllegalArgumentException(
              "Unknown option '" + argv[i] + "'; known: " + String.join(", ", OPTIONS));
        }
        if (args.put(argv[i], argv[i + 1]) != null) {
          throw new IllegalArgumentException(argv[i] + " is given twice");
        }
      }
      ImmutableSet<String> relationNames =
          ImmutableSet.<String>builder()
              .addAll(RELATIONS.stream().map(Relation::name).iterator())
              .add(BYTECODE)
              .build();
      ImmutableSet<String> known =
          ImmutableSet.<String>builder().addAll(relationNames).add("none").build();
      ImmutableList<String> relations = names(args, "--relations", relationNames, known);
      if (relations.contains("none") && relations.size() > 1) {
        throw new IllegalArgumentException(
            "--relations takes 'none' only alone, got '" + args.get("--relations") + "'");
      }
      return new Arguments(
          names(args, "--configs", CONFIGS.keySet(), CONFIGS.keySet()),
          RELATIONS.stream()
              .filter(relation -> relations.contains(relation.name()))
              .collect(ImmutableList.toImmutableList()),
          relations.contains(BYTECODE),
          (int) number("--mutants", args.getOrDefault("--mutants", "3"), 0, Integer.MAX_VALUE),
          names(args, "--mutators", ImmutableSet.of("annotation"), MUTATORS),
          names(args, "--seeds", ImmutableSet.of("tests"), null),
          names(args, "--generator-seeds", ImmutableSet.of("1"), null).stream()
              .map(seed -> number("--generator-seeds", seed, Long.MIN_VALUE, Long.MAX_VALUE))
              .collect(ImmutableList.toImmutableList()),
          (int)
              number(
                  "--limit",
                  args.getOrDefault("--limit", "" + Integer.MAX_VALUE),
                  1,
                  Integer.MAX_VALUE),
          args.getOrDefault("--filter", ""),
          Duration.ofMinutes(
              number(
                  "--max-minutes", args.getOrDefault("--max-minutes", "60"), 1, Integer.MAX_VALUE)),
          number(
              "--random-seed",
              args.getOrDefault("--random-seed", "1"),
              Long.MIN_VALUE,
              Long.MAX_VALUE));
    }

    /**
     * Returns the comma-separated names {@code option} lists, or {@code defaults} if it is absent.
     *
     * @param known the names the option takes, or null if it takes others too
     */
    private static ImmutableList<String> names(
        Map<String, String> args,
        String option,
        Set<String> defaults,
        @Nullable Set<String> known) {
      String value = args.get(option);
      if (value == null) {
        return ImmutableList.copyOf(defaults);
      }
      Set<String> names = new LinkedHashSet<>();
      for (String name : value.split(",", -1)) {
        if (known != null && !known.contains(name)) {
          throw new IllegalArgumentException(
              option + " does not take '" + name + "'; known: " + String.join(", ", known));
        }
        if (!names.add(name)) {
          throw new IllegalArgumentException(option + " names '" + name + "' twice");
        }
      }
      return ImmutableList.copyOf(names);
    }

    private static long number(String option, String value, long min, long max) {
      try {
        long number = Long.parseLong(value);
        if (number >= min && number <= max) {
          return number;
        }
      } catch (NumberFormatException e) {
        // The range message names the option, which this exception does not.
      }
      throw new IllegalArgumentException(
          option + " takes a whole number from " + min + " to " + max + ", got '" + value + "'");
    }

    /** Returns every value the findings of a run depend on, as sentences for the report. */
    String describe() {
      List<String> relationNames = new ArrayList<>();
      relations.forEach(relation -> relationNames.add(relation.name()));
      if (bytecode) {
        relationNames.add(BYTECODE);
      }
      return "Configurations: "
          + String.join(", ", configs)
          + ". Relations: "
          + (relationNames.isEmpty() ? "none" : String.join(", ", relationNames))
          + ". Seeds: "
          + String.join(", ", sources)
          + (sources.contains(GENERATED) ? ", generator seeds " + generatorSeeds : "")
          + (filter.isEmpty() ? "" : ", filter " + code(filter))
          + (limit == Integer.MAX_VALUE ? "" : ", limit " + limit)
          + ". Mutators: "
          + String.join(", ", mutators)
          + ", "
          + mutants
          + " mutants per seed and configuration, random seed "
          + randomSeed
          + ".";
    }
  }

  /**
   * A seed and the one configuration it runs under, or null to run it under every configuration of
   * the run.
   *
   * @param seed the seed
   * @param config a key of {@link #CONFIGS}, or null
   */
  record Input(Seed seed, @Nullable String config) {}

  /**
   * The seeds and growth families the arguments of a run select.
   *
   * @param arguments the arguments, as sentences for the report
   * @param seeds the seeds, in the order the run checks them
   * @param unreadable the names of the test chains that {@link SeedExtractor} skipped
   * @param growth what the growth oracle checks, or null if {@code --seeds} does not name it
   */
  record Selection(
      String arguments,
      ImmutableList<Input> seeds,
      ImmutableList<String> unreadable,
      @Nullable GrowthSelection growth) {}

  /**
   * The families of the growth oracle that a run checks, and under which configurations.
   *
   * @param families the families, in the order the run checks them
   * @param configs the names in {@link #GROWTH_CONFIGS} that the run selects; where there is none,
   *     {@code families} is empty too
   */
  record GrowthSelection(
      ImmutableList<BoundGraphGenerator.Family> families, ImmutableList<String> configs) {

    /**
     * Returns the families whose name contains {@code filter}, under the growth configurations
     * among {@code configs}.
     */
    static GrowthSelection of(String filter, List<String> configs) {
      ImmutableList<String> growthConfigs =
          GROWTH_CONFIGS.stream()
              .filter(configs::contains)
              .collect(ImmutableList.toImmutableList());
      return new GrowthSelection(
          BoundGraphGenerator.families().stream()
              .filter(f -> !growthConfigs.isEmpty() && f.name().contains(filter))
              .collect(ImmutableList.toImmutableList()),
          growthConfigs);
    }

    /** Returns why there is no family, for a selection without one. */
    String whyEmpty() {
      return configs.isEmpty()
          ? BOUND_GRAPHS + " runs only under " + String.join(", ", GROWTH_CONFIGS)
          : "--filter matches no growth family";
    }
  }

  /** Returns the seeds and families {@code args} selects; there is at least one of either. */
  private static Selection select(Arguments args, Path module) throws IOException {
    Selection all = inputs(args.sources(), args.generatorSeeds(), module);
    ImmutableList<Input> seeds =
        all.seeds().stream()
            .filter(i -> i.seed().name().contains(args.filter()))
            .filter(i -> i.config() == null || args.configs().contains(i.config()))
            .limit(args.limit())
            .collect(ImmutableList.toImmutableList());
    GrowthSelection growth =
        all.growth() == null ? null : GrowthSelection.of(args.filter(), args.configs());
    if (seeds.isEmpty() && (growth == null || growth.families().isEmpty())) {
      String seedName = "seed name, such as GenericsTests.java#testFoo";
      String familyName =
          "family name, such as 'back-edge none assignment'; "
              + BOUND_GRAPHS
              + " runs only under "
              + String.join(", ", GROWTH_CONFIGS);
      String selected;
      String filtered;
      if (growth == null) {
        selected = "seed";
        filtered = seedName;
      } else if (args.sources().equals(List.of(BOUND_GRAPHS))) {
        selected = "growth family";
        filtered = familyName;
      } else {
        selected = "seed or growth family";
        filtered = seedName + ", or of the " + familyName;
      }
      throw new IllegalArgumentException(
          "No "
              + selected
              + " of --seeds "
              + String.join(",", args.sources())
              + " matches --filter '"
              + args.filter()
              + "' and --configs "
              + String.join(",", args.configs())
              + "; the filter is a substring of the "
              + filtered);
    }
    return new Selection(
        args.describe(),
        seeds,
        all.unreadable().stream()
            .filter(name -> name.contains(args.filter()))
            .collect(ImmutableList.toImmutableList()),
        growth);
  }

  /**
   * Returns the seeds of every source the class comment lists, in the order of {@code sources}, and
   * every growth family under every growth configuration if {@code sources} names it.
   *
   * @param generatorSeeds the seeds of the covering arrays for the {@code generated} source
   * @param module the directory relative paths in {@code sources} start from
   */
  static Selection inputs(List<String> sources, List<Long> generatorSeeds, Path module)
      throws IOException {
    ImmutableList.Builder<Input> result = ImmutableList.builder();
    ImmutableList.Builder<String> unreadable = ImmutableList.builder();
    GrowthSelection growth = null;
    for (String source : sources) {
      if (source.equals(GENERATED)) {
        for (long generatorSeed : generatorSeeds) {
          for (CombinationGenerator.Row row : CombinationGenerator.generate(generatorSeed)) {
            result.add(
                new Input(
                    new Seed("generated " + row, ImmutableList.of(row.source())), row.config()));
          }
        }
        continue;
      }
      if (source.equals(BOUND_GRAPHS)) {
        growth = GrowthSelection.of("", GROWTH_CONFIGS);
        continue;
      }
      ImmutableList<Seed> seeds;
      Path dir = module.resolve(source.substring(source.indexOf(':') + 1));
      if (source.equals("tests")) {
        SeedExtractor.Extraction extraction = SeedExtractor.extract(module.resolve(TESTS));
        unreadable.addAll(extraction.skipped());
        seeds = extraction.seeds();
      } else if (source.startsWith("samples:")) {
        seeds = DirectorySeeds.samples(dir);
      } else if (source.startsWith("files:")) {
        seeds = DirectorySeeds.perFile(dir, false);
      } else if (source.startsWith("files-marked:")) {
        seeds = DirectorySeeds.perFile(dir, true);
      } else {
        throw new IllegalArgumentException(
            "Unknown seed source '"
                + source
                + "'; known: tests, generated, samples:<dir>, files:<dir>, files-marked:<dir>, "
                + BOUND_GRAPHS);
      }
      seeds.forEach(s -> result.add(new Input(s, null)));
    }
    return new Selection(String.join(", ", sources), result.build(), unreadable.build(), growth);
  }

  /**
   * Returns {@code count} mutants of {@code seed} drawn from {@code candidates} for {@code config},
   * or an empty list if {@code candidates} is empty. The mutants depend only on the arguments, so
   * adding, removing, or filtering out other seeds leaves them unchanged.
   */
  static ImmutableList<Variant> mutants(
      Seed seed, List<Mutation> candidates, String config, long randomSeed, int count) {
    Random random =
        new Random(
            Hashing.farmHashFingerprint64()
                .newHasher()
                .putLong(randomSeed)
                .putString(seed.name(), UTF_8)
                .putString(config, UTF_8)
                .hash()
                .asLong());
    ImmutableList.Builder<Variant> result = ImmutableList.builder();
    for (int i = 0; i < count; i++) {
      Variant variant = AnnotationMutator.mutate(seed, candidates, random, MAX_MUTATIONS);
      if (variant == null) {
        break;
      }
      result.add(variant);
    }
    return result.build();
  }

  /**
   * Returns the mutations of {@code seed} that the mutators of this runner propose. Only the crash
   * oracle draws on them, since mutations change what the code means.
   */
  ImmutableList<Mutation> candidates(Seed seed) {
    ImmutableList.Builder<Mutation> result = ImmutableList.builder();
    if (mutators.contains("annotation")) {
      result.addAll(AnnotationMutator.candidates(seed));
    }
    if (mutators.contains("type")) {
      result.addAll(TypeMutator.candidates(seed));
    }
    return result.build();
  }

  /**
   * Runs every oracle over {@code seed} under each of {@code configs}.
   *
   * @param bytecode whether to compare each unit against the others compiled to class files
   * @throws RunTimedOutException if a NullAway run took longer than the timeout; the runner cannot
   *     check another seed after it
   */
  void check(
      Seed seed,
      List<String> configs,
      List<Relation> relations,
      boolean bytecode,
      long randomSeed,
      int mutants) {
    ImmutableList<Mutation> candidates;
    try {
      candidates = mutants == 0 ? ImmutableList.of() : candidates(seed);
    } catch (RuntimeException | AssertionError | StackOverflowError e) {
      count("mutant: " + REWRITE_FAILED);
      System.err.println("Finding mutations of " + seed.name() + " failed:");
      e.printStackTrace();
      candidates = ImmutableList.of();
    }
    Map<Relation, ImmutableList<ImmutableList<Source>>> variants = new LinkedHashMap<>();
    for (Relation relation : relations) {
      long started = System.nanoTime();
      try {
        variants.put(relation, relation.variants(seed));
      } catch (RuntimeException | AssertionError | StackOverflowError e) {
        // A defect of the harness, not of NullAway: the run goes on without this relation's pair.
        count(relation.name() + ": " + REWRITE_FAILED);
        System.err.println("Rewriting " + seed.name() + " by " + relation.name() + " failed:");
        e.printStackTrace();
      }
      millis.merge(
          relation.name() + " rewrite", (System.nanoTime() - started) / 1_000_000, Long::sum);
    }
    boolean compiled = false;
    String error = "";
    for (String config : configs) {
      ImmutableList<String> options = CONFIGS.get(config);
      Outcome baseline = run("seed", seed.name(), config, options, seed.sources(), null);
      if (baseline.status() == Status.INVALID) {
        error = baseline.detail();
      } else {
        compiled = true;
      }
      if (baseline.status() == Status.OK) {
        variants.forEach(
            (relation, list) -> checkRelation(relation, list, seed, config, options, baseline));
        if (bytecode) {
          checkBytecode(seed, config, options, baseline);
        }
      }
      for (Variant variant : mutants(seed, candidates, config, randomSeed, mutants)) {
        String origin =
            seed.name()
                + " with "
                + String.join(
                    "; ", variant.mutations().stream().map(Mutation::description).toList());
        run("mutant", origin, config, options, variant.sources(), null);
      }
    }
    if (compiled) {
      checked++;
    } else {
      uncompilable.put(seed.name(), firstLine(error));
    }
  }

  private static String firstLine(String text) {
    return text.lines().findFirst().orElse("");
  }

  /**
   * Compares {@code baseline} with a run over the first variant of {@code relation} that javac
   * accepts, trying the variants in order.
   */
  private void checkRelation(
      Relation relation,
      ImmutableList<ImmutableList<Source>> variants,
      Seed seed,
      String config,
      List<String> options,
      Outcome baseline) {
    if (variants.isEmpty()) {
      count(relation.name() + ": not applicable");
      return;
    }
    for (ImmutableList<Source> variant : variants) {
      Outcome outcome =
          run(
              relation.name(),
              seed.name() + " rewritten by " + relation.name(),
              config,
              options,
              variant,
              null);
      if (outcome.status() == Status.OK) {
        compare(
            relation.name(),
            config,
            seed.name(),
            seed.sources(),
            variant,
            keys(baseline.warnings()),
            keys(outcome.warnings()));
        return;
      }
      if (outcome.status() == Status.CRASH) {
        return;
      }
    }
  }

  /**
   * For each unit of a seed with several, compares its warnings in {@code baseline} with a run over
   * that unit alone, against the other units compiled to class files. Does nothing for a seed that
   * declares an annotation of source retention.
   */
  private void checkBytecode(Seed seed, String config, List<String> options, Outcome baseline) {
    // A class file has no annotation of source retention, so it states another nullness than the
    // source if the annotation is one NullAway reads.
    if (seed.sources().size() < 2
        || seed.sources().stream().anyMatch(s -> SOURCE_RETENTION.matcher(s.text()).find())) {
      return;
    }
    for (int client = 0; client < seed.sources().size(); client++) {
      Source clientSource = seed.sources().get(client);
      List<Source> library = new ArrayList<>(seed.sources());
      library.remove(client);
      Path classes = Compiler.createTempDirectory();
      try {
        long started = System.nanoTime();
        boolean libraryCompiled = compiler.compileWithoutNullAway(library, classes);
        millis.merge(BYTECODE + " library", (System.nanoTime() - started) / 1_000_000, Long::sum);
        if (!libraryCompiled) {
          count(BYTECODE + ": library does not compile alone");
          continue;
        }
        ImmutableList<Source> clientOnly = ImmutableList.of(clientSource);
        Outcome outcome =
            run(
                BYTECODE,
                seed.name()
                    + " with "
                    + clientSource.path()
                    + " compiled against the others' class files",
                config,
                options,
                clientOnly,
                classes,
                seed.sources());
        if (outcome.status() == Status.OK) {
          compare(
              BYTECODE,
              config,
              seed.name(),
              seed.sources(),
              clientOnly,
              keys(onlyIn(clientSource.path(), baseline.warnings())),
              keys(outcome.warnings()));
        }
      } finally {
        Compiler.deleteRecursively(classes);
      }
    }
  }

  /** Runs NullAway once, counts the outcome, and records it if NullAway crashed. */
  private Outcome run(
      String kind,
      String origin,
      String config,
      List<String> options,
      ImmutableList<Source> sources,
      @Nullable Path classes) {
    return run(kind, origin, config, options, sources, classes, sources);
  }

  /**
   * Runs NullAway once, counts the outcome, and records it if NullAway crashed.
   *
   * @param classes a directory of class files {@code sources} compile against, or null for none
   * @param reproduction the sources a crash report keeps: {@code sources}, plus the sources of the
   *     class files in {@code classes}, which the run deletes afterwards
   * @throws RunTimedOutException if the run took longer than the timeout, after recording it as a
   *     crash if plain javac compiles {@code sources} in that time
   */
  private Outcome run(
      String kind,
      String origin,
      String config,
      List<String> options,
      ImmutableList<Source> sources,
      @Nullable Path classes,
      ImmutableList<Source> reproduction) {
    return timedRun(kind, origin, config, options, sources, classes, reproduction).outcome();
  }

  /**
   * Like {@link #run(String, String, String, List, ImmutableList, Path, ImmutableList)}, and also
   * returns the time the run took, from submitting it to its outcome, by {@link #ticker}.
   */
  private GrowthOracle.Run timedRun(
      String kind,
      String origin,
      String config,
      List<String> options,
      ImmutableList<Source> sources,
      @Nullable Path classes,
      ImmutableList<Source> reproduction) {
    long started = ticker.read();
    Future<Outcome> run = runs.submit(() -> compiler.runNullAway(sources, options, classes));
    Outcome outcome;
    try {
      wait.await(run);
      outcome = run.get();
    } catch (TimeoutException e) {
      millis.merge(kind, (ticker.read() - started) / 1_000_000, Long::sum);
      count(kind + ": TIMEOUT");
      String trace = timeoutTrace();
      String slow = "a NullAway run";
      try {
        if (compilesWithoutNullAway(sources, classes)) {
          recordCrash(config, origin, reproduction, trace);
        }
      } catch (TimeoutException javacTimeout) {
        slow = "javac alone";
      }
      timedOut = slow + " took longer than " + runTimeout.toSeconds() + " s on " + origin;
      throw new RunTimedOutException("Stopped after " + timedOut, e);
    } catch (ExecutionException e) {
      // Compiler reports a checker's exception as a CRASH outcome, so this one is the harness's.
      Throwables.throwIfUnchecked(e.getCause());
      throw new IllegalStateException(e.getCause());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
    long nanos = ticker.read() - started;
    millis.merge(kind, nanos / 1_000_000, Long::sum);
    count(kind + ": " + outcome.status());
    if (outcome.status() == Status.CRASH) {
      recordCrash(config, origin, reproduction, outcome.detail());
    }
    return new GrowthOracle.Run(outcome, Duration.ofNanos(nanos));
  }

  /** Returns the program of a growth family at a depth. */
  @FunctionalInterface
  interface Programs {
    Source source(BoundGraphGenerator.Family family, int depth);
  }

  /**
   * Checks each family of {@code selection} under each of its configurations in turn until {@code
   * deadline} passes, unless a run of the seeds already took longer than the timeout. A family run
   * that does stops the remaining families.
   *
   * @param programs the programs to compile, {@link BoundGraphGenerator.Family#source} unless a
   *     test replaces some
   */
  void checkGrowth(GrowthSelection selection, Programs programs, Instant deadline, Clock clock) {
    if (timedOut != null) {
      return;
    }
    boolean warm = false;
    for (BoundGraphGenerator.Family family : selection.families()) {
      if (clock.instant().isAfter(deadline)) {
        System.out.println("Stopped at the time budget after " + growth.size() + " families");
        return;
      }
      Map<String, GrowthOracle.Result> results = new LinkedHashMap<>();
      growth.put(family, results);
      try {
        if (!warm) {
          // The first run of a JVM also loads and compiles javac, Error Prone, and NullAway, and
          // can take seconds on a busy machine, so its time is not judged.
          int depth = GrowthOracle.DEPTHS.get(0);
          GrowthOracle.Run warmUp =
              growthRun(
                  WARM_UP,
                  family,
                  depth,
                  selection.configs().get(0),
                  programs.source(family, depth));
          // A program that javac rejects does not reach Error Prone and NullAway.
          warm = warmUp.outcome().status() != Status.INVALID;
        }
        for (String config : selection.configs()) {
          GrowthOracle.Result result = checkGrowth(family, config, programs);
          results.put(config, result);
          if (rejected(result)) {
            // javac runs alike under every configuration, so the next one would reject it too.
            break;
          }
        }
      } catch (RunTimedOutException e) {
        System.out.println(e.getMessage());
        return;
      } catch (RuntimeException | Error e) {
        // A defect of the harness, not of NullAway: the run goes on with the next family and fails.
        harnessFailures.put(family.name(), e);
        System.err.println("Checking " + family.name() + " failed:");
        e.printStackTrace();
      }
      if (growth.size() % 25 == 0) {
        System.out.println(
            growth.size()
                + "/"
                + selection.families().size()
                + " growth families, growth findings: "
                + growthFindings().size());
      }
    }
  }

  /**
   * Checks {@code family} with {@link GrowthOracle} under {@code config}, a key of {@link
   * #CONFIGS}, and records a run that crashes as a crash.
   *
   * @throws RunTimedOutException if one run took longer than the timeout, after recording it as a
   *     crash if plain javac compiles the program in that time
   */
  private GrowthOracle.Result checkGrowth(
      BoundGraphGenerator.Family family, String config, Programs programs) {
    return GrowthOracle.check(
        family,
        config,
        depth -> programs.source(family, depth),
        (depth, source) -> growthRun(BOUND_GRAPHS, family, depth, config, source));
  }

  /**
   * Runs NullAway once on {@code source}, the program of {@code family} at {@code depth}.
   *
   * @param kind the kind of run to count it as
   */
  private GrowthOracle.Run growthRun(
      String kind, BoundGraphGenerator.Family family, int depth, String config, Source source) {
    return timedRun(
        kind,
        family.name() + " at depth " + depth,
        config,
        CONFIGS.get(config),
        ImmutableList.of(source),
        null,
        ImmutableList.of(source));
  }

  /** Returns whether javac rejected a program of a family. */
  private static boolean rejected(GrowthOracle.Result result) {
    return result instanceof GrowthOracle.Stopped stopped
        && stopped.outcome().status() == Status.INVALID;
  }

  /** Returns the names of the families with a program that javac rejected, quoted as code. */
  private ImmutableList<String> rejectedFamilies() {
    return growth.entrySet().stream()
        .filter(e -> e.getValue().values().stream().anyMatch(OracleRunner::rejected))
        .map(e -> code(e.getKey().name()))
        .collect(ImmutableList.toImmutableList());
  }

  /** Returns every growth finding, sorted by the name of its configuration, then of its family. */
  private ImmutableList<GrowthOracle.Finding> growthFindings() {
    return growth.values().stream()
        .flatMap(results -> results.values().stream())
        .filter(GrowthOracle.Finding.class::isInstance)
        .map(GrowthOracle.Finding.class::cast)
        .sorted(
            Comparator.comparing(GrowthOracle.Finding::config)
                .thenComparing(f -> f.family().name()))
        .collect(ImmutableList.toImmutableList());
  }

  /**
   * Returns whether the time of {@code family} was measured: under each of {@code configs}, a run
   * was slow or every depth ran fast.
   */
  private boolean measured(BoundGraphGenerator.Family family, List<String> configs) {
    Map<String, GrowthOracle.Result> results = growth.getOrDefault(family, Map.of());
    return configs.stream()
        .map(results::get)
        .allMatch(result -> result != null && !(result instanceof GrowthOracle.Stopped));
  }

  /** Returns the families of {@code selection} whose time was not measured. */
  private ImmutableList<BoundGraphGenerator.Family> unmeasured(GrowthSelection selection) {
    return selection.families().stream()
        .filter(family -> !measured(family, selection.configs()))
        .collect(ImmutableList.toImmutableList());
  }

  /** Returns how many families of {@code selection} the run checked, out of how many. */
  private static String checkedFamilies(GrowthSelection selection, int unmeasured) {
    int families = selection.families().size();
    return (families - unmeasured) + " of " + families + " growth families";
  }

  /**
   * Returns whether the run stopped before the check of {@code family} ended: at the time budget
   * before it began, or after a timeout.
   */
  private boolean cutShort(BoundGraphGenerator.Family family, List<String> configs) {
    Map<String, GrowthOracle.Result> results = growth.get(family);
    return results == null
        || (!harnessFailures.containsKey(family.name())
            && results.values().stream().noneMatch(OracleRunner::rejected)
            && !results.keySet().containsAll(configs));
  }

  /** Returns why the time of {@code family}, one of {@link #unmeasured}, was not measured. */
  private String whyUnmeasured(BoundGraphGenerator.Family family, List<String> configs) {
    if (cutShort(family, configs)) {
      return whyCutShort("its check");
    }
    Throwable thrown = harnessFailures.get(family.name());
    if (thrown != null) {
      return harnessThrew(thrown);
    }
    List<String> reasons = new ArrayList<>();
    growth
        .get(family)
        .forEach((config, result) -> {
          if (result instanceof GrowthOracle.Stopped stopped) {
            reasons.add(
                rejected(result)
                    ? "javac rejects its program of depth "
                        + stopped.depth()
                        + ": "
                        + code(firstLine(stopped.outcome().detail()))
                    : "NullAway crashed at depth " + stopped.depth() + " under " + code(config));
          }
        });
    return String.join("; ", reasons);
  }

  /** Returns why the run stopped, as the reason that {@code checks} did not end. */
  private String whyCutShort(String checks) {
    return timedOut == null
        ? "the time budget ran out before " + checks
        : "the run stopped before " + checks + " finished";
  }

  private static String harnessThrew(Throwable thrown) {
    return "the harness threw " + code(firstLine(thrown.toString()));
  }

  /**
   * Returns whether plain javac compiles {@code sources}. It runs on a thread and with a file
   * manager of its own, since a NullAway run that timed out still uses {@link #runs} and {@link
   * #compiler}.
   *
   * @throws TimeoutException if javac takes longer than the timeout of a NullAway run
   */
  private boolean compilesWithoutNullAway(ImmutableList<Source> sources, @Nullable Path classes)
      throws TimeoutException {
    FutureTask<Boolean> run =
        new FutureTask<>(() -> new Compiler().errorWithoutNullAway(sources, classes) == null);
    Thread thread = new Thread(run, "nullaway-oracles-javac");
    thread.setDaemon(true);
    thread.start();
    try {
      wait.await(run);
      return run.get();
    } catch (ExecutionException e) {
      Throwables.throwIfUnchecked(e.getCause());
      throw new IllegalStateException(e.getCause());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /**
   * Returns the stack of the thread that runs NullAway, printed as the stack trace of a {@link
   * TimeoutException}, so that {@link CrashSignature} names the NullAway method the run was in.
   */
  private String timeoutTrace() {
    StringBuilder trace =
        new StringBuilder(
            TimeoutException.class.getName()
                + ": NullAway ran longer than "
                + runTimeout.toSeconds()
                + " s\n");
    Thread thread = runThread;
    StackTraceElement[] frames = thread == null ? new StackTraceElement[0] : thread.getStackTrace();
    for (StackTraceElement frame : frames) {
      trace.append("\tat ").append(frame).append('\n');
    }
    return trace.toString();
  }

  /**
   * Counts a crash under its signature, and keeps its input if that is the smallest seen with the
   * signature. Prints the first crash of each signature, so that the log of a run that does not
   * live to write its report has it.
   */
  private void recordCrash(
      String config, String origin, ImmutableList<Source> sources, String detail) {
    String signature = CrashSignature.of(detail);
    Crash previous = crashes.get(signature);
    if (previous == null) {
      System.out.println("Crash under " + config + ": " + signature + " on " + origin);
    }
    if (previous == null || size(sources) < size(previous.sources())) {
      int occurrences = previous == null ? 1 : previous.occurrences() + 1;
      crashes.put(signature, new Crash(signature, config, origin, sources, detail, occurrences));
    } else {
      crashes.put(
          signature,
          new Crash(
              previous.signature(),
              previous.config(),
              previous.origin(),
              previous.sources(),
              previous.detail(),
              previous.occurrences() + 1));
    }
  }

  /**
   * Counts a pair as agreeing or diverging, and records a divergence with the warning keys that
   * only one side has.
   *
   * @param left the seed
   * @param right the rewrite, or the one unit {@code bytecode} compiled alone
   */
  private void compare(
      String relation,
      String config,
      String seed,
      ImmutableList<Source> left,
      ImmutableList<Source> right,
      Multiset<String> leftWarnings,
      Multiset<String> rightWarnings) {
    if (leftWarnings.equals(rightWarnings)) {
      count(relation + ": agree");
      return;
    }
    count(relation + ": DIVERGE");
    Divergence divergence =
        new Divergence(
            relation + "-" + (divergences.size() + 1),
            relation,
            config,
            seed,
            left,
            right,
            ImmutableList.copyOf(Multisets.difference(leftWarnings, rightWarnings)),
            ImmutableList.copyOf(Multisets.difference(rightWarnings, leftWarnings)));
    divergences.add(divergence);
    group(divergence, "left", divergence.onlyLeft());
    group(divergence, "right", divergence.onlyRight());
  }

  /** Adds each of {@code warningKeys}, reported only on {@code side}, to its divergence group. */
  private void group(Divergence divergence, String side, List<String> warningKeys) {
    for (String warningKey : warningKeys) {
      String template = warningKey.substring(warningKey.indexOf(SEPARATOR) + SEPARATOR.length());
      GroupKey key = new GroupKey(divergence.relation(), divergence.seed(), side, template);
      groups
          .computeIfAbsent(
              key,
              k ->
                  new Group(
                      known.divergence(k.relation(), k.seed(), k.side(), k.template()).orElse(null),
                      new TreeSet<>(),
                      divergence.directory()))
          .configs()
          .add(divergence.config());
    }
  }

  /**
   * Keys each warning by its unit, its line, and its message with every quoted span replaced by
   * {@code '_'}, every {@code (line N)} by {@code (line _)}, and the name of an overridden method
   * by {@code _}. Tabs become spaces. A rewrite may change an expression NullAway quotes, such as
   * {@code 'x'} becoming {@code '(x)'}, without changing the warning.
   */
  private static Multiset<String> keys(List<Warning> warnings) {
    Multiset<String> result = HashMultiset.create();
    for (Warning w : warnings) {
      String message =
          OVERRIDDEN.matcher(w.message()).replaceAll("parameter in overridden method _ is @");
      message = QUOTED_SOURCE.matcher(message).replaceAll("$1 '_'");
      message = QUOTED.matcher(message).replaceAll("'_'");
      message = LINE_REFERENCE.matcher(message).replaceAll("(line _)");
      // A tab separates the fields of a line of the known findings.
      message = message.replace('\t', ' ');
      result.add(w.path() + ":" + w.line() + SEPARATOR + message);
    }
    return result;
  }

  private static ImmutableList<Warning> onlyIn(String path, List<Warning> warnings) {
    return warnings.stream()
        .filter(w -> w.path().equals(path))
        .collect(ImmutableList.toImmutableList());
  }

  private static int size(List<Source> sources) {
    return sources.stream().mapToInt(s -> s.text().length()).sum();
  }

  private void count(String key) {
    counters.merge(key, 1, Integer::sum);
  }

  /** Returns whether a crash signature the known findings do not list was seen. */
  boolean foundNewCrash() {
    return newCrashes().findAny().isPresent();
  }

  /** Returns whether the run fails, for any of the reasons {@link #failureReasons} gives. */
  boolean failed(Selection selection) {
    return !failureReasons(selection).isEmpty();
  }

  /**
   * Returns why a run of {@code selection} fails, one clause per reason, or an empty list if it
   * passes.
   */
  private ImmutableList<String> failureReasons(Selection selection) {
    ImmutableList.Builder<String> reasons = ImmutableList.builder();
    if (foundNewCrash()) {
      reasons.add("it saw a crash signature that " + KNOWN + " does not list");
    }
    if (newGrowth().findAny().isPresent()) {
      reasons.add("it saw a growth finding that " + KNOWN + " does not list");
    }
    if (timedOut != null) {
      reasons.add(timedOut);
    }
    if (!harnessFailures.isEmpty()) {
      reasons.add(
          "the harness threw on "
              + String.join(
                  ", ", harnessFailures.keySet().stream().map(OracleRunner::code).toList()));
    }
    if (!rejectedFamilies().isEmpty()) {
      reasons.add(
          "plain javac rejects a generated program of " + String.join(", ", rejectedFamilies()));
    }
    if (rewriteFailures() > 0) {
      reasons.add("a relation or a mutator threw");
    }
    if (!selection.seeds().isEmpty() && checked == 0) {
      reasons.add("it checked no seed");
    }
    GrowthSelection families = selection.growth();
    if (families != null
        && !families.families().isEmpty()
        && unmeasured(families).size() == families.families().size()
        && rejectedFamilies().isEmpty()
        && newGrowth().findAny().isEmpty()) {
      reasons.add(noFamilyChecked(families));
    }
    return reasons.build();
  }

  /** Returns the reason a run that checked no family of {@code selection} fails, with its cause. */
  private String noFamilyChecked(GrowthSelection selection) {
    BoundGraphGenerator.Family first = selection.families().get(0);
    int others = selection.families().size() - 1;
    return "it checked no growth family ("
        + code(first.name())
        + ": "
        + whyUnmeasured(first, selection.configs())
        + (others == 0 ? "" : ", and " + others + " more in report.md")
        + ")";
  }

  /** Returns how many times a relation or a mutator threw on a seed. */
  private int rewriteFailures() {
    return counters.entrySet().stream()
        .filter(e -> e.getKey().endsWith(": " + REWRITE_FAILED))
        .mapToInt(Map.Entry::getValue)
        .sum();
  }

  private Stream<GrowthOracle.Finding> newGrowth() {
    return growthFindings().stream().filter(f -> known.growth(f.family().name()).isEmpty());
  }

  private Stream<Crash> newCrashes() {
    return crashes.values().stream().filter(c -> known.crash(c.signature()).isEmpty());
  }

  /**
   * Writes {@code report.md}, {@code summary.md}, {@code new-findings.tsv}, and one directory per
   * finding under {@code out}, replacing what was there.
   *
   * @param done how many seeds ran to the end, those the harness threw on included
   * @param selection what the arguments of the run selected
   * @param elapsed the wall-clock time of the run
   * @return the text of {@code summary.md}
   */
  String writeReport(Path out, int done, Selection selection, Duration elapsed) throws IOException {
    if (Files.exists(out)) {
      Compiler.deleteRecursively(out);
    }
    Files.createDirectories(out);
    for (Crash crash : crashes.values()) {
      Path dir = out.resolve(crashDirectory(crash));
      writeSources(dir.resolve("src"), crash.sources());
      Files.writeString(
          dir.resolve("README.md"),
          "# "
              + code(crash.signature())
              + "\n\nKnown: "
              + known.crash(crash.signature()).map(Verdict::toString).orElse("no, new")
              + "\n\nConfiguration: `"
              + crash.config()
              + "` "
              + CONFIGS.get(crash.config())
              + "\n\nNullAway runs with this signature: "
              + crash.occurrences()
              + "\n\nSmallest input: "
              + code(crash.origin())
              + "\n\n```text\n"
              + crash.detail()
              + "\n```\n");
    }
    for (Divergence d : divergences) {
      Path dir = out.resolve(d.directory());
      writeSources(dir.resolve("left"), d.left());
      writeSources(dir.resolve("right"), d.right());
      Files.writeString(
          dir.resolve("README.md"),
          "# "
              + d.relation()
              + ": "
              + d.seed()
              + "\n\nConfiguration: `"
              + d.config()
              + "` "
              + CONFIGS.get(d.config())
              + "\n\n`left` is the seed, `right` "
              + (d.relation().equals(BYTECODE)
                  ? "the one unit compiled against the class files of the others in `left`"
                  : "the rewrite")
              + ".\n\nOnly in `left`:\n\n"
              + bullets(d.onlyLeft())
              + "\nOnly in `right`:\n\n"
              + bullets(d.onlyRight()));
    }
    ImmutableList<GrowthOracle.Finding> findings = growthFindings();
    for (GrowthOracle.Finding finding : findings) {
      Path dir = out.resolve(growthDirectory(findings, finding));
      writeSources(dir.resolve("src"), List.of(finding.source()));
      StringBuilder table = new StringBuilder("| Depth | Time |\n| --- | --- |\n");
      for (GrowthOracle.Measurement m : finding.measurements()) {
        table
            .append("| ")
            .append(m.depth())
            .append(" | ")
            .append(seconds(m.elapsed()))
            .append(" |\n");
      }
      Files.writeString(
          dir.resolve("README.md"),
          "# "
              + finding.family().name()
              + "\n\nKnown: "
              + known.growth(finding.family().name()).map(Verdict::toString).orElse("no, new")
              + "\n\nConfiguration: `"
              + finding.config()
              + "` "
              + CONFIGS.get(finding.config())
              + "\n\nThe run at depth "
              + finding.slow().depth()
              + (finding.measurements().size() > 1
                  ? " was slow"
                  : ", the first, was already slow, so how the time grows is not known")
              + "; `src` holds its program.\n\n"
              + slowRule()
              + "\n\n"
              + table);
    }
    String summary = summary(done, selection, elapsed);
    Files.writeString(out.resolve("summary.md"), summary);
    Files.writeString(out.resolve("report.md"), report(done, selection, elapsed));
    Files.writeString(out.resolve("new-findings.tsv"), newFindings());
    return summary;
  }

  /**
   * Returns every new crash signature, growth finding, and divergence group as a line of the {@link
   * KnownFindings} format, with {@code TODO} for the verdict, which a person replaces before
   * copying the line into {@value #KNOWN}.
   */
  private String newFindings() {
    StringBuilder lines = new StringBuilder();
    newCrashes().forEach(c -> lines.append("crash\t").append(c.signature()).append("\tTODO\n"));
    // A family slow under two configurations takes one entry, which matches it under both.
    newGrowth()
        .map(f -> "growth\t" + f.family().name().replace(' ', '\t') + "\tTODO\n")
        .distinct()
        .forEach(lines::append);
    groups.forEach((k, g) -> {
      if (g.verdict() == null) {
        lines
            .append(String.join("\t", "divergence", k.relation(), k.seed(), k.side(), k.template()))
            .append("\tTODO\n");
      }
    });
    return lines.toString();
  }

  /**
   * Returns the directory of {@code finding}, numbered by its position in {@code findings}.
   *
   * @param findings every growth finding, in the order of {@link #growthFindings}
   */
  private static String growthDirectory(
      ImmutableList<GrowthOracle.Finding> findings, GrowthOracle.Finding finding) {
    return "growth-" + (findings.indexOf(finding) + 1);
  }

  /** Returns {@code elapsed} in seconds with two decimals, such as {@code 1.90 s}. */
  private static String seconds(Duration elapsed) {
    return String.format(Locale.ROOT, "%.2f s", elapsed.toMillis() / 1000.0);
  }

  /** Returns when a run is slow, as a sentence, with the limits of {@link GrowthOracle}. */
  private static String slowRule() {
    return "A run is slow if it takes at least "
        + seconds(GrowthOracle.SLOW_RUN)
        + ", or at least "
        + seconds(GrowthOracle.JUMP_FLOOR)
        + " and at least "
        + GrowthOracle.JUMP_RATIO
        + " times as long as the run one level before it, or "
        + GrowthOracle.WIDE_STEP_JUMP_RATIO
        + " times as long as the run two levels before it.";
  }

  /**
   * Returns where and when the run of a growth finding was slow: the configuration, the slow depth,
   * and the depth before it, if any.
   */
  private static String slowRun(GrowthOracle.Finding finding) {
    ImmutableList<GrowthOracle.Measurement> m = finding.measurements();
    GrowthOracle.Measurement slow = finding.slow();
    return " under `"
        + finding.config()
        + "`: depth "
        + slow.depth()
        + (m.size() > 1 ? "" : ", the first,")
        + " took "
        + seconds(slow.elapsed())
        + (m.size() > 1
            ? ", after "
                + seconds(m.get(m.size() - 2).elapsed())
                + " at depth "
                + m.get(m.size() - 2).depth()
            : "");
  }

  private String crashDirectory(Crash crash) {
    return "crash-" + (new ArrayList<>(crashes.keySet()).indexOf(crash.signature()) + 1);
  }

  /**
   * Returns the text of {@code summary.md}: the counts, every new crash and growth finding, and the
   * first 30 new divergence groups. It names the directory of each finding as text, without a link.
   */
  private String summary(int done, Selection selection, Duration elapsed) {
    StringBuilder s = new StringBuilder("## NullAway oracles\n\n");
    s.append(header(done, selection, elapsed));
    List<Crash> newCrashes = newCrashes().toList();
    long newGroups = groups.values().stream().filter(g -> g.verdict() == null).count();
    s.append("| | New | Known |\n| --- | --- | --- |\n");
    s.append("| Crash signatures | ")
        .append(newCrashes.size())
        .append(" | ")
        .append(crashes.size() - newCrashes.size())
        .append(" |\n");
    s.append("| Divergence groups | ")
        .append(newGroups)
        .append(" | ")
        .append(groups.size() - newGroups)
        .append(" |\n");
    GrowthSelection families = selection.growth();
    ImmutableList<GrowthOracle.Finding> findings = growthFindings();
    List<GrowthOracle.Finding> newGrowth = newGrowth().toList();
    if (families != null) {
      boolean noneChecked = unmeasured(families).size() == families.families().size();
      s.append("| Growth findings | ")
          .append(
              noneChecked && findings.isEmpty()
                  ? "not checked | not checked"
                  : newGrowth.size() + " | " + (findings.size() - newGrowth.size()))
          .append(" |\n");
    }
    s.append('\n').append(compilations()).append('\n');
    int rewriteFailures = rewriteFailures();
    if (rewriteFailures > 0) {
      s.append("A relation or a mutator threw ")
          .append(rewriteFailures)
          .append(rewriteFailures == 1 ? " time" : " times")
          .append("; standard error has the stack traces.\n\n");
    }
    s.append("### New crashes\n\n");
    if (newCrashes.isEmpty()) {
      s.append("None.\n");
    }
    for (Crash crash : newCrashes) {
      s.append("- ")
          .append(code(crash.signature()))
          .append(", ")
          .append(crash.occurrences())
          .append(crash.occurrences() == 1 ? " run" : " runs")
          .append(", smallest input under `")
          .append(crash.config())
          .append("`: ")
          .append(code(crash.origin()))
          .append(" (")
          .append(crashDirectory(crash))
          .append(")\n");
    }
    if (families != null) {
      s.append("\n### New growth findings\n\n");
      if (newGrowth.isEmpty()) {
        s.append(noGrowthFindings(families));
      } else {
        s.append(slowRule()).append("\n\n");
      }
      for (GrowthOracle.Finding finding : newGrowth) {
        s.append("- ")
            .append(code(finding.family().name()))
            .append(slowRun(finding))
            .append(" (")
            .append(growthDirectory(findings, finding))
            .append(")\n");
      }
    }
    s.append("\n### New divergence groups\n\n");
    int shown = 0;
    for (Map.Entry<GroupKey, Group> e : groups.entrySet()) {
      if (e.getValue().verdict() != null) {
        continue;
      }
      if (++shown > 30) {
        s.append("- and ").append(newGroups - 30).append(" more in report.md\n");
        break;
      }
      GroupKey k = e.getKey();
      s.append("- ")
          .append(k.relation())
          .append(", ")
          .append(code(k.seed()))
          .append(", only ")
          .append(where(k.side()))
          .append(": ")
          .append(code(k.template()))
          .append(" (")
          .append(e.getValue().example())
          .append(")\n");
    }
    if (shown == 0) {
      s.append("None.\n");
    }
    s.append(
        "\nThe report artifact holds report.md, the sources of every finding, and new-findings.tsv,"
            + " the new findings as lines for known-findings.tsv.\n");
    return s.toString();
  }

  /** Returns the full report. */
  private String report(int done, Selection selection, Duration elapsed) {
    StringBuilder r = new StringBuilder("# NullAway oracles\n\n");
    r.append(header(done, selection, elapsed));
    r.append(compilations());

    r.append(
        selection.growth() == null
            ? "\n## Seeds that were not checked\n\n"
            : "\n## Seeds and growth families that were not checked\n\n");
    unchecked(r, done, selection);

    r.append("\n## New crashes\n\n");
    crashList(r, newCrashes().toList());
    r.append("\n## Known crashes\n\n");
    crashList(
        r, crashes.values().stream().filter(c -> known.crash(c.signature()).isPresent()).toList());

    if (selection.growth() != null) {
      r.append("\n## New growth findings\n\n");
      ImmutableList<GrowthOracle.Finding> findings = growthFindings();
      growthList(r, selection.growth(), findings, newGrowth().toList());
      r.append("\n## Known growth findings\n\n");
      growthList(
          r,
          selection.growth(),
          findings,
          findings.stream().filter(f -> known.growth(f.family().name()).isPresent()).toList());
    }

    r.append("\n## New divergence groups\n\n");
    groupTable(r, false);
    r.append("\n## Known divergence groups\n\n");
    groupTable(r, true);

    r.append("\n## Known findings not seen in this run\n\n");
    ImmutableList<KnownFindings.Entry> unmatched = known.unmatched();
    if (unmatched.isEmpty()) {
      r.append("None.\n");
    }
    for (KnownFindings.Entry entry : unmatched) {
      r.append("- line ")
          .append(entry.line())
          .append(": ")
          .append(code(entry.key().replace('\t', ' ')))
          .append(", ")
          .append(entry.verdict())
          .append('\n');
    }
    r.append(
        "\nA finding goes unseen when it is fixed, when no mutant of this run reproduces it, when"
            + " its seed or growth family was not checked, when the run stopped early (at its time budget or after a"
            + " timeout), or when the arguments left out its seed, growth family, configuration, or relation.\n");

    r.append("\n## Counters\n\n");
    counters.forEach((k, v) -> r.append("- ").append(k).append(": ").append(v).append('\n'));
    r.append("\n## Seconds by kind of run\n\n");
    millis.forEach((k, v) -> r.append("- ").append(k).append(": ").append(v / 1000).append('\n'));
    return r.toString();
  }

  /**
   * Returns what both files open with: how many of the selected seeds and growth families were
   * checked and why the others were not, the arguments of the run, and why the run fails if it
   * does.
   */
  private String header(int done, Selection selection, Duration elapsed) {
    StringBuilder h = new StringBuilder("JDK ").append(Runtime.version()).append(", ");
    h.append(checked).append(" of ").append(selection.seeds().size()).append(" seeds checked");
    if (!uncompilable.isEmpty()) {
      h.append(", ").append(uncompilable.size()).append(" compile under no configuration");
    }
    GrowthSelection families = selection.growth();
    if (families != null && !families.families().isEmpty()) {
      h.append(", ").append(checkedFamilies(families, unmeasured(families).size()));
      h.append(" checked under ").append(String.join(", ", families.configs()));
    }
    if (timedOut != null) {
      h.append(", stopped after ").append(timedOut);
    } else if (done < selection.seeds().size()
        || (families != null && growth.size() < families.families().size())) {
      h.append(", stopped at the time budget");
    }
    h.append(", ").append(elapsed.toMinutes()).append(" min ");
    h.append(elapsed.toSecondsPart()).append(" s.\n\n");
    h.append(selection.arguments()).append("\n\n");
    ImmutableList<String> reasons = failureReasons(selection);
    if (!reasons.isEmpty()) {
      h.append("**The run fails:** ").append(String.join("; ", reasons)).append(".\n\n");
    }
    return h.toString();
  }

  /**
   * Appends the seeds that did not compile, the seeds the harness threw on, those that were not
   * read, or that the run stopped before, and every growth family that was not checked.
   */
  private void unchecked(StringBuilder r, int done, Selection selection) {
    int left = selection.seeds().size() - done;
    int start = r.length();
    uncompilable.forEach((seed, error) ->
        r.append("- ").append(code(seed)).append(": ").append(code(error)).append('\n'));
    harnessFailures.forEach((seed, thrown) ->
        r.append("- ").append(code(seed)).append(": ").append(harnessThrew(thrown)).append('\n'));
    for (String chain : selection.unreadable()) {
      r.append("- ")
          .append(code(chain))
          .append(": the units it compiles are not known from its file\n");
    }
    if (left > 0) {
      r.append("- ").append(code(selection.seeds().get(done).seed().name()));
      if (left > 1) {
        r.append(" and every seed after it, ").append(left).append(" in all");
      }
      r.append(": the run stopped before it finished\n");
    }
    if (selection.growth() != null) {
      uncheckedFamilies(r, selection.growth());
    }
    if (r.length() == start) {
      r.append("None.\n");
    }
  }

  /**
   * Appends the families of {@code selection} that were not checked, except those the harness threw
   * on, which {@link #unchecked} lists with the seeds it threw on.
   */
  private void uncheckedFamilies(StringBuilder r, GrowthSelection selection) {
    if (selection.families().isEmpty()) {
      r.append("- every growth family: ").append(selection.whyEmpty()).append('\n');
      return;
    }
    List<BoundGraphGenerator.Family> cutShort = new ArrayList<>();
    for (BoundGraphGenerator.Family family : unmeasured(selection)) {
      if (cutShort(family, selection.configs())) {
        cutShort.add(family);
      } else if (!harnessFailures.containsKey(family.name())) {
        r.append("- ")
            .append(code(family.name()))
            .append(": ")
            .append(whyUnmeasured(family, selection.configs()))
            .append('\n');
      }
    }
    if (!cutShort.isEmpty()) {
      r.append("- ").append(code(cutShort.get(0).name()));
      if (cutShort.size() > 1) {
        r.append(" and every growth family after it, ").append(cutShort.size()).append(" in all");
      }
      r.append(": ")
          .append(whyCutShort(cutShort.size() > 1 ? "their checks" : "its check"))
          .append('\n');
    }
  }

  /**
   * Returns a table of NullAway runs by kind and outcome, and of comparisons by relation. Its time
   * column counts the NullAway runs alone, without rewriting the seeds or compiling the libraries
   * of {@code bytecode}.
   */
  private String compilations() {
    StringBuilder t =
        new StringBuilder(
            "| Kind | OK | INVALID | CRASH | TIMEOUT | Agree | Diverge | Seconds in NullAway runs |\n");
    t.append("| --- | --- | --- | --- | --- | --- | --- | --- |\n");
    Set<String> kinds = new TreeSet<>();
    counters.keySet().forEach(k -> kinds.add(k.substring(0, k.indexOf(':'))));
    for (String kind : kinds) {
      t.append("| ").append(kind);
      for (String column : List.of("OK", "INVALID", "CRASH", "TIMEOUT", "agree", "DIVERGE")) {
        t.append(" | ").append(counters.getOrDefault(kind + ": " + column, 0));
      }
      t.append(" | ").append(millis.getOrDefault(kind, 0L) / 1000).append(" |\n");
    }
    return t.toString();
  }

  /** Appends one item per crash, linked to its directory. */
  private void crashList(StringBuilder r, List<Crash> list) {
    if (list.isEmpty()) {
      r.append("None.\n");
    }
    for (Crash crash : list) {
      Optional<Verdict> verdict = known.crash(crash.signature());
      r.append("- [")
          .append(code(crash.signature()))
          .append("](")
          .append(crashDirectory(crash))
          .append("/README.md)")
          .append(verdict.map(v -> ", " + v).orElse(""))
          .append(", ")
          .append(crash.occurrences())
          .append(crash.occurrences() == 1 ? " run" : " runs")
          .append(", smallest input under `")
          .append(crash.config())
          .append("`\n");
    }
  }

  /**
   * Returns what a section without a growth finding says: whether there is none to report, or the
   * run did not check every family of {@code selection}.
   */
  private String noGrowthFindings(GrowthSelection selection) {
    if (selection.families().isEmpty()) {
      return "Not checked: " + selection.whyEmpty() + ".\n";
    }
    int unmeasured = unmeasured(selection).size();
    return unmeasured == 0
        ? "None.\n"
        : "None; " + checkedFamilies(selection, unmeasured) + " were checked.\n";
  }

  /**
   * Appends one item per growth finding of {@code list}, linked to its directory.
   *
   * @param findings every growth finding, in the order of {@link #growthFindings}
   */
  private void growthList(
      StringBuilder r,
      GrowthSelection selection,
      ImmutableList<GrowthOracle.Finding> findings,
      List<GrowthOracle.Finding> list) {
    if (list.isEmpty()) {
      r.append(noGrowthFindings(selection));
    }
    for (GrowthOracle.Finding finding : list) {
      r.append("- [")
          .append(code(finding.family().name()))
          .append("](")
          .append(growthDirectory(findings, finding))
          .append("/README.md)")
          .append(slowRun(finding))
          .append(known.growth(finding.family().name()).map(v -> ", " + v).orElse(""))
          .append('\n');
    }
  }

  /** Appends a table of the divergence groups that are known, or of those that are new. */
  private void groupTable(StringBuilder r, boolean knownGroups) {
    StringBuilder rows = new StringBuilder();
    groups.forEach((k, g) -> {
      if ((g.verdict() != null) == knownGroups) {
        rows.append("| ")
            .append(k.relation())
            .append(" | ")
            .append(cell(k.seed()))
            .append(" | ")
            .append(where(k.side()))
            .append(" | ")
            .append(cell(k.template()))
            .append(" | ")
            .append(String.join(", ", g.configs()))
            .append(" | [")
            .append(g.example())
            .append("](")
            .append(g.example())
            .append("/README.md) |")
            .append(knownGroups ? " " + g.verdict() + " |" : "")
            .append('\n');
      }
    });
    if (rows.length() == 0) {
      r.append("None.\n");
      return;
    }
    r.append("| Relation | Seed | Only | Template | Configurations | Example |")
        .append(knownGroups ? " Verdict |\n" : "\n")
        .append("| --- | --- | --- | --- | --- | --- |")
        .append(knownGroups ? " --- |\n" : "\n")
        .append(rows);
  }

  /** Returns where a warning on {@code side} of a {@link GroupKey} was reported. */
  private static String where(String side) {
    return side.equals("left") ? "on the seed" : "on the rewrite";
  }

  /** Returns {@code text} as Markdown inline code. */
  private static String code(String text) {
    return "`" + text.replace('`', '\'') + "`";
  }

  /** Returns {@code text} as Markdown inline code that is safe in a table cell. */
  private static String cell(String text) {
    return code(text).replace("|", "\\|");
  }

  private static String bullets(List<String> lines) {
    StringBuilder result = new StringBuilder();
    lines.forEach(l -> result.append("- ").append(code(l)).append('\n'));
    return result.length() == 0 ? "- nothing\n" : result.toString();
  }

  private static void writeSources(Path dir, List<Source> sources) throws IOException {
    for (Source s : sources) {
      Path file = dir.resolve(s.path());
      Files.createDirectories(file.getParent());
      Files.writeString(file, s.text());
    }
  }
}
