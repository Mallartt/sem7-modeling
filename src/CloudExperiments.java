import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.ToDoubleFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reproducible paired replications, sensitivity experiments and parameter selection. */
public class CloudExperiments {
    private static final int MAIN_REPS = 30, SENSITIVITY_REPS = 15, GRID_REPS = 15;
    private static final int ANALYTICAL_REPS = 15;
    private static final double REQUIRED_SUCCESS = .95;
    private static Path results;
    private static final Map<String, ToDoubleFunction<CloudSimulation.Summary>> METRICS = new LinkedHashMap<>();
    static {
        METRICS.put("arrivals", s -> s.arrivals);
        METRICS.put("accepted", s -> s.accepted);
        METRICS.put("completed", s -> s.completed);
        METRICS.put("rejected_429", s -> s.rejected429);
        METRICS.put("overflow", s -> s.overflow);
        METRICS.put("timeouts", s -> s.timeouts);
        METRICS.put("success_within_slo", s -> s.successWithinSlo);
        METRICS.put("late_slo", s -> s.lateSlo);
        METRICS.put("success_rate", s -> s.successRate);
        METRICS.put("rejected_rate", s -> s.rejectedRate);
        METRICS.put("timeout_rate", s -> s.timeoutRate);
        METRICS.put("late_slo_rate", s -> s.lateSloRate);
        METRICS.put("instance_hours", s -> s.instanceHours);
        METRICS.put("mean_response_seconds", s -> s.meanResponseSeconds);
        METRICS.put("p95_response_seconds", s -> s.p95ResponseSeconds);
        METRICS.put("mean_wait_seconds", s -> s.meanWaitSeconds);
        METRICS.put("p95_wait_seconds", s -> s.p95WaitSeconds);
        METRICS.put("utilization", s -> s.utilization);
        METRICS.put("mean_queue", s -> s.meanQueue);
        METRICS.put("max_queue", s -> s.maxQueue);
        METRICS.put("mean_active_instances", s -> s.meanActiveInstances);
        METRICS.put("drain_seconds", s -> s.drainSeconds);
    }

    private static class Stats {
        final int n;
        final double mean, sd, se, lo, hi;
        Stats(double[] values) {
            double[] x = Arrays.stream(values).filter(Double::isFinite).toArray();
            n = x.length;
            if (n == 0) { mean = sd = se = lo = hi = Double.NaN; return; }
            mean = Arrays.stream(x).average().orElse(Double.NaN);
            double sum = 0;
            for (double v : x) sum += (v - mean) * (v - mean);
            sd = n > 1 ? Math.sqrt(sum / (n - 1)) : Double.NaN;
            se = sd / Math.sqrt(n);
            double margin = n > 1 ? t95(n - 1) * se : Double.NaN;
            lo = mean - margin;
            hi = mean + margin;
        }
        String row() { return n + "," + f(mean) + "," + f(sd) + "," + f(se) + "," + f(lo) + "," + f(hi); }
    }

    public static void main(String[] args) throws Exception {
        Path root = args.length > 0 ? Path.of(args[0]).toAbsolutePath() : Path.of(".").toAbsolutePath();
        CloudSimulation.Config config = loadConfig(root.resolve("config.json"));
        results = root.resolve("results");
        Files.createDirectories(results);
        write("experiment_manifest.json", manifest(config));
        List<List<CloudSimulation.RequestSpec>> traces = new ArrayList<>();
        for (int seed = 1; seed <= MAIN_REPS; seed++) traces.add(CloudSimulation.generateTrace(config, seed));
        mainExperiment(config, traces);
        startupSensitivity(config, traces);
        maxSensitivity(config, traces);
        parameterGrid(config, traces);
        analyticalValidation();
        write("verification.txt", "All experiments completed with exact request and accepted-work balances.\n"
                + "Each terminal request, waiting deadline, completed service duration, snapshot balance,\n"
                + "queue bound, active/pending resource bound and token bound was checked.\n"
                + "Main: 30 paired seeds x 4 policies = 120 runs.\n"
                + "Startup: 4 values x 2 policies x 15 paired seeds = 120 runs.\n"
                + "Maximum instances: 4 values x 2 policies x 15 paired seeds = 120 runs.\n"
                + "Parameter grid: 3 x 3 settings x 15 paired seeds = 135 runs.\n"
                + "M/M/2 validation: 15 seeds, 36000 seconds each, warmup 3600 seconds.\n"
                + "Total: 510 actual simulation runs, excluding deterministic unit tests.\n"
                + "All main/sensitivity/grid policies use the same arrival and service trace for the same seed.\n"
                + "95% confidence intervals: two-sided Student t on independent replication estimates.\n"
                + "The paired effects use within-seed differences before computing their confidence intervals.\n");
        System.out.println("COMPLETE: 510 experiment runs plus deterministic tests; results=" + results);
    }

    private static CloudSimulation simulate(CloudSimulation.Config c, CloudSimulation.Policy p,
                                            int seed, List<CloudSimulation.RequestSpec> trace) {
        CloudSimulation simulation = new CloudSimulation(c, p, seed, trace);
        simulation.finish();
        CloudSimulationTest.verifyLogs(simulation);
        return simulation;
    }

    private static void mainExperiment(CloudSimulation.Config c,
                                       List<List<CloudSimulation.RequestSpec>> traces) throws IOException {
        System.out.println("Running main experiment: 30 paired seeds, four policies...");
        Map<String, List<CloudSimulation.Summary>> groups = new LinkedHashMap<>();
        StringBuilder raw = new StringBuilder(CloudSimulation.summaryHeader()).append('\n');
        for (CloudSimulation.Policy policy : CloudSimulation.Policy.values()) groups.put(policy.toString(), new ArrayList<>());
        for (int seed = 1; seed <= MAIN_REPS; seed++) {
            for (CloudSimulation.Policy policy : CloudSimulation.Policy.values()) {
                CloudSimulation simulation = simulate(c, policy, seed, traces.get(seed - 1));
                CloudSimulation.Summary summary = simulation.summary();
                groups.get(policy.toString()).add(summary);
                raw.append(CloudSimulation.summaryRow(summary)).append('\n');
                if (seed == 1) simulation.export(results.resolve("representative_seed1").resolve(policy.toString().toLowerCase(Locale.ROOT)));
            }
        }
        write("main_replications.csv", raw.toString());
        aggregate("main_aggregate.csv", "policy", groups);
        StringBuilder paired = new StringBuilder("reference,policy,metric,n,mean_difference,sd_difference,se_difference,ci95_low,ci95_high\n");
        for (String reference : List.of("BASELINE", "AUTOSCALE")) {
            for (String policy : groups.keySet()) {
                if (policy.equals(reference) || reference.equals("AUTOSCALE") && !policy.equals("COMBINED")) continue;
                for (String metric : List.of("success_rate", "instance_hours", "mean_response_seconds", "p95_response_seconds", "timeout_rate", "rejected_rate")) {
                    double[] differences = new double[MAIN_REPS];
                    for (int i = 0; i < MAIN_REPS; i++) differences[i] = METRICS.get(metric).applyAsDouble(groups.get(policy).get(i))
                            - METRICS.get(metric).applyAsDouble(groups.get(reference).get(i));
                    paired.append(reference).append(',').append(policy).append(',').append(metric).append(',')
                            .append(new Stats(differences).row()).append('\n');
                }
            }
        }
        write("paired_effects.csv", paired.toString());
        StringBuilder traceCsv = new StringBuilder("id,arrival_seconds,service_seconds,offered_rate\n");
        long id = 1;
        for (CloudSimulation.RequestSpec request : traces.get(0)) traceCsv.append(id++).append(',')
                .append(f(request.time)).append(',').append(f(request.serviceSeconds)).append(',')
                .append(f(loadRate(c, request.time))).append('\n');
        write("trace_seed1.csv", traceCsv.toString());
        StringBuilder profile = new StringBuilder("start_seconds,end_seconds,target_rate,expected_per_replication,observed_mean_count,observed_sd_count,observed_mean_rate\n");
        for (int k = 0; k < c.loadStarts.length; k++) {
            double start = c.loadStarts[k];
            double end = k + 1 < c.loadStarts.length ? c.loadStarts[k + 1] : c.horizonSeconds;
            double[] counts = new double[MAIN_REPS];
            for (int i = 0; i < MAIN_REPS; i++) for (CloudSimulation.RequestSpec request : traces.get(i))
                if (request.time >= start && request.time < end) counts[i]++;
            Stats stats = new Stats(counts);
            profile.append(f(start)).append(',').append(f(end)).append(',').append(f(c.loadRates[k])).append(',')
                    .append(f((end - start) * c.loadRates[k])).append(',').append(f(stats.mean)).append(',')
                    .append(f(stats.sd)).append(',').append(f(stats.mean / (end - start))).append('\n');
        }
        write("trace_profile_validation.csv", profile.toString());
        for (String policy : groups.keySet()) {
            Stats success = stats(groups.get(policy), "success_rate"), cost = stats(groups.get(policy), "instance_hours");
            System.out.printf(Locale.ROOT, "%s: success=%.6f [%.6f, %.6f], instance-hours=%.6f%n",
                    policy, success.mean, success.lo, success.hi, cost.mean);
        }
    }

    private static void startupSensitivity(CloudSimulation.Config base,
                                           List<List<CloudSimulation.RequestSpec>> traces) throws IOException {
        System.out.println("Running startup sensitivity: 0/30/60/120 seconds...");
        Map<String, List<CloudSimulation.Summary>> groups = new LinkedHashMap<>();
        StringBuilder raw = new StringBuilder("startup_seconds,").append(CloudSimulation.summaryHeader()).append('\n');
        for (int startup : new int[]{0, 30, 60, 120}) {
            CloudSimulation.Config c = base.copy();
            c.startupSeconds = startup;
            for (CloudSimulation.Policy policy : List.of(CloudSimulation.Policy.AUTOSCALE, CloudSimulation.Policy.COMBINED)) {
                String key = startup + "," + policy;
                List<CloudSimulation.Summary> summaries = new ArrayList<>();
                groups.put(key, summaries);
                for (int seed = 1; seed <= SENSITIVITY_REPS; seed++) {
                    CloudSimulation.Summary s = simulate(c, policy, seed, traces.get(seed - 1)).summary();
                    summaries.add(s);
                    raw.append(startup).append(',').append(CloudSimulation.summaryRow(s)).append('\n');
                }
            }
        }
        write("sensitivity_startup_replications.csv", raw.toString());
        aggregate("sensitivity_startup_aggregate.csv", "startup_seconds,policy", groups);
    }

    private static void maxSensitivity(CloudSimulation.Config base,
                                       List<List<CloudSimulation.RequestSpec>> traces) throws IOException {
        System.out.println("Running instance-limit sensitivity: 4/6/8/10...");
        Map<String, List<CloudSimulation.Summary>> groups = new LinkedHashMap<>();
        StringBuilder raw = new StringBuilder("max_instances,").append(CloudSimulation.summaryHeader()).append('\n');
        for (int maximum : new int[]{4, 6, 8, 10}) {
            CloudSimulation.Config c = base.copy();
            c.maxInstances = maximum;
            for (CloudSimulation.Policy policy : List.of(CloudSimulation.Policy.AUTOSCALE, CloudSimulation.Policy.COMBINED)) {
                String key = maximum + "," + policy;
                List<CloudSimulation.Summary> summaries = new ArrayList<>();
                groups.put(key, summaries);
                for (int seed = 1; seed <= SENSITIVITY_REPS; seed++) {
                    CloudSimulation.Summary s = simulate(c, policy, seed, traces.get(seed - 1)).summary();
                    summaries.add(s);
                    raw.append(maximum).append(',').append(CloudSimulation.summaryRow(s)).append('\n');
                }
            }
        }
        write("sensitivity_max_instances_replications.csv", raw.toString());
        aggregate("sensitivity_max_instances_aggregate.csv", "max_instances,policy", groups);
    }

    private static void parameterGrid(CloudSimulation.Config base,
                                      List<List<CloudSimulation.RequestSpec>> traces) throws IOException {
        System.out.println("Running combined-policy parameter grid: nine settings, 15 paired seeds...");
        Map<String, List<CloudSimulation.Summary>> groups = new LinkedHashMap<>();
        StringBuilder raw = new StringBuilder("target_utilization,admission_utilization,")
                .append(CloudSimulation.summaryHeader()).append('\n');
        StringBuilder selection = new StringBuilder("target_utilization,admission_utilization,n,mean_success_rate,success_ci95_low,success_ci95_high,mean_instance_hours,cost_ci95_low,cost_ci95_high,mean_rejected_rate,mean_timeout_rate,feasible_mean,feasible_lower_ci\n");
        String bestKey = null;
        double bestCost = Double.POSITIVE_INFINITY;
        String robustKey = null;
        double robustCost = Double.POSITIVE_INFINITY;
        for (double target : new double[]{.65, .75, .85}) {
            for (double admission : new double[]{.70, .85, .95}) {
                CloudSimulation.Config c = base.copy();
                c.targetUtilization = target;
                c.admissionUtilization = admission;
                String key = f(target) + "," + f(admission);
                List<CloudSimulation.Summary> summaries = new ArrayList<>();
                groups.put(key, summaries);
                for (int seed = 1; seed <= GRID_REPS; seed++) {
                    CloudSimulation.Summary s = simulate(c, CloudSimulation.Policy.COMBINED, seed, traces.get(seed - 1)).summary();
                    summaries.add(s);
                    raw.append(key).append(',').append(CloudSimulation.summaryRow(s)).append('\n');
                }
                Stats success = stats(summaries, "success_rate"), cost = stats(summaries, "instance_hours");
                boolean feasible = success.mean >= REQUIRED_SUCCESS;
                boolean robust = success.lo >= REQUIRED_SUCCESS;
                selection.append(key).append(',').append(summaries.size()).append(',').append(f(success.mean)).append(',')
                        .append(f(success.lo)).append(',').append(f(success.hi)).append(',').append(f(cost.mean)).append(',')
                        .append(f(cost.lo)).append(',').append(f(cost.hi)).append(',')
                        .append(f(stats(summaries, "rejected_rate").mean)).append(',')
                        .append(f(stats(summaries, "timeout_rate").mean)).append(',')
                        .append(feasible).append(',').append(robust).append('\n');
                if (feasible && cost.mean < bestCost) { bestCost = cost.mean; bestKey = key; }
                if (robust && cost.mean < robustCost) { robustCost = cost.mean; robustKey = key; }
            }
        }
        write("parameter_grid_replications.csv", raw.toString());
        aggregate("parameter_grid_aggregate.csv", "target_utilization,admission_utilization", groups);
        write("parameter_selection.csv", selection.toString());
        String outcome = "Criterion: minimize mean instance-hours over the nine tested COMBINED settings,\n"
                + "subject to mean success_within_slo / offered >= " + REQUIRED_SUCCESS + ".\n"
                + "Point-estimate optimum: " + (bestKey == null ? "NO FEASIBLE TESTED SETTING" : bestKey + "; cost=" + f(bestCost)) + ".\n"
                + "Additional conservative check: lower endpoint of two-sided 95% t confidence interval >= " + REQUIRED_SUCCESS + ".\n"
                + "Optimum satisfying the conservative check: " + (robustKey == null ? "NO FEASIBLE TESTED SETTING" : robustKey + "; cost=" + f(robustCost)) + ".\n"
                + "This is a finite-grid sample-based choice, not a proof of a global optimum or a deployment guarantee.\n"
                + "Fifteen common seeds were used across every setting; no unreported tuning seeds were used.\n";
        write("parameter_selection.txt", outcome);
        System.out.println(outcome.replace('\n', ' '));
    }

    private static void analyticalValidation() throws IOException {
        System.out.println("Running independent stationary M/M/2 validation with warmup...");
        CloudSimulation.Config c = new CloudSimulation.Config();
        c.horizonSeconds = 36000;
        c.minInstances = c.initialInstances = c.maxInstances = 2;
        c.queueCapacity = 1000000;
        c.waitingDeadlineSeconds = 1e9;
        c.responseSloSeconds = 1e9;
        c.loadStarts = new double[]{0};
        c.loadRates = new double[]{5};
        double warmup = 3600;
        double[] utilization = new double[ANALYTICAL_REPS], wait = new double[ANALYTICAL_REPS];
        double[] response = new double[ANALYTICAL_REPS], rate = new double[ANALYTICAL_REPS];
        StringBuilder raw = new StringBuilder("seed,warmup_seconds,horizon_seconds,observed_arrivals,offered_rate,mean_wait_seconds,mean_response_seconds,utilization\n");
        for (int seed = 1; seed <= ANALYTICAL_REPS; seed++) {
            CloudSimulation simulation = new CloudSimulation(c, CloudSimulation.Policy.BASELINE, seed);
            simulation.finish();
            CloudSimulationTest.verifyLogs(simulation);
            long count = 0;
            double sumWait = 0, sumResponse = 0, busy = 0;
            for (CloudSimulation.Request request : simulation.requests) {
                if (request.arrival >= warmup) {
                    count++;
                    sumWait += request.waitSeconds();
                    sumResponse += request.responseSeconds();
                }
                busy += Math.max(0, Math.min(request.end, c.horizonSeconds) - Math.max(request.start, warmup));
            }
            rate[seed - 1] = count / (c.horizonSeconds - warmup);
            wait[seed - 1] = sumWait / count;
            response[seed - 1] = sumResponse / count;
            utilization[seed - 1] = busy / (2 * (c.horizonSeconds - warmup));
            raw.append(seed).append(',').append(f(warmup)).append(',').append(f(c.horizonSeconds)).append(',')
                    .append(count).append(',').append(f(rate[seed - 1])).append(',').append(f(wait[seed - 1])).append(',')
                    .append(f(response[seed - 1])).append(',').append(f(utilization[seed - 1])).append('\n');
        }
        write("analytical_validation_replications.csv", raw.toString());
        double lambda = 5, mu = 1 / c.meanServiceSeconds, rho = lambda / (2 * mu), a = lambda / mu;
        double p0 = 1 / (1 + a + a * a / (2 * (1 - rho)));
        double pWait = p0 * a * a / (2 * (1 - rho));
        double wq = pWait / (2 * mu - lambda);
        StringBuilder aggregate = new StringBuilder("metric,analytical,n,observed_mean,sd,se,ci95_low,ci95_high,relative_error,analytic_within_ci\n");
        appendValidation(aggregate, "offered_rate", lambda, rate);
        appendValidation(aggregate, "utilization", rho, utilization);
        appendValidation(aggregate, "mean_wait_seconds", wq, wait);
        appendValidation(aggregate, "mean_response_seconds", wq + c.meanServiceSeconds, response);
        write("analytical_validation.csv", aggregate.toString());
    }

    private static void appendValidation(StringBuilder csv, String metric, double analytic, double[] values) {
        Stats s = new Stats(values);
        csv.append(metric).append(',').append(f(analytic)).append(',').append(s.row()).append(',')
                .append(f((s.mean - analytic) / analytic)).append(',').append(analytic >= s.lo && analytic <= s.hi).append('\n');
        System.out.printf(Locale.ROOT, "M/M/2 %s: analytic=%.9f observed=%.9f CI=[%.9f, %.9f]%n", metric, analytic, s.mean, s.lo, s.hi);
    }

    private static Stats stats(List<CloudSimulation.Summary> summaries, String metric) {
        return new Stats(summaries.stream().mapToDouble(METRICS.get(metric)).toArray());
    }
    private static void aggregate(String filename, String groupHeader,
                                  Map<String, List<CloudSimulation.Summary>> groups) throws IOException {
        StringBuilder csv = new StringBuilder(groupHeader).append(",metric,n,mean,sd,se,ci95_low,ci95_high\n");
        for (Map.Entry<String, List<CloudSimulation.Summary>> group : groups.entrySet())
            for (String metric : METRICS.keySet()) csv.append(group.getKey()).append(',').append(metric).append(',')
                    .append(stats(group.getValue(), metric).row()).append('\n');
        write(filename, csv.toString());
    }
    private static void write(String filename, String text) throws IOException {
        Files.writeString(results.resolve(filename), text, StandardCharsets.UTF_8);
    }
    private static String f(double x) { return CloudSimulation.f(x); }
    private static double loadRate(CloudSimulation.Config c, double time) {
        for (int k = c.loadStarts.length - 1; k >= 0; k--) if (time >= c.loadStarts[k]) return c.loadRates[k];
        throw new IllegalArgumentException("Time before profile starts");
    }

    /** Exact tabulated two-sided 95% critical values for the experiment sample sizes. */
    private static double t95(int df) {
        double[] values = {Double.NaN, 12.706204736, 4.302652730, 3.182446305, 2.776445105,
                2.570581836, 2.446911851, 2.364624252, 2.306004135, 2.262157163, 2.228138852,
                2.200985160, 2.178812830, 2.160368656, 2.144786688, 2.131449546, 2.119905299,
                2.109815578, 2.100922040, 2.093024054, 2.085963447, 2.079613845, 2.073873068,
                2.068657610, 2.063898562, 2.059538553, 2.055529439, 2.051830516, 2.048407142,
                2.045229642, 2.042272456};
        if (df < 1 || df >= values.length) throw new IllegalArgumentException("Unsupported CI degrees of freedom: " + df);
        return values[df];
    }

    /** This config has a fixed flat numeric schema; invalid/missing values fail early. */
    public static CloudSimulation.Config loadConfig(Path path) throws IOException {
        String json = Files.readString(path, StandardCharsets.UTF_8);
        CloudSimulation.Config c = new CloudSimulation.Config();
        c.horizonSeconds = number(json, "horizonSeconds");
        c.meanServiceSeconds = number(json, "meanServiceSeconds");
        c.minInstances = integer(json, "minInstances");
        c.initialInstances = integer(json, "initialInstances");
        c.maxInstances = integer(json, "maxInstances");
        c.queueCapacity = integer(json, "queueCapacity");
        c.waitingDeadlineSeconds = number(json, "waitingDeadlineSeconds");
        c.responseSloSeconds = number(json, "responseSloSeconds");
        c.monitorSeconds = number(json, "monitorSeconds");
        c.targetUtilization = number(json, "targetUtilization");
        c.lowUtilization = number(json, "lowUtilization");
        c.lowWindows = integer(json, "lowWindows");
        c.cooldownSeconds = number(json, "cooldownSeconds");
        c.startupSeconds = number(json, "startupSeconds");
        c.admissionUtilization = number(json, "admissionUtilization");
        c.bucketTokensPerInstance = number(json, "bucketTokensPerInstance");
        c.loadStarts = array(json, "loadStarts");
        c.loadRates = array(json, "loadRates");
        c.validate();
        return c;
    }
    private static double number(String text, String name) {
        Matcher match = Pattern.compile("\\\"" + Pattern.quote(name) + "\\\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)").matcher(text);
        if (!match.find()) throw new IllegalArgumentException("Missing numeric config key: " + name);
        double value = Double.parseDouble(match.group(1));
        if (match.find()) throw new IllegalArgumentException("Duplicate config key: " + name);
        return value;
    }
    private static int integer(String text, String name) {
        double value = number(text, name);
        if (value != (int) value) throw new IllegalArgumentException("Non-integer config key: " + name);
        return (int) value;
    }
    private static double[] array(String text, String name) {
        Matcher match = Pattern.compile("\\\"" + Pattern.quote(name) + "\\\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(text);
        if (!match.find()) throw new IllegalArgumentException("Missing array config key: " + name);
        String[] parts = match.group(1).split(",");
        double[] values = new double[parts.length];
        for (int i = 0; i < parts.length; i++) values[i] = Double.parseDouble(parts[i].trim());
        if (match.find()) throw new IllegalArgumentException("Duplicate config key: " + name);
        return values;
    }
    private static String manifest(CloudSimulation.Config c) {
        return "{\n"
                + "  \"engine\": \"CloudSimulation Java17 discrete-event\",\n"
                + "  \"mainReplications\": 30,\n"
                + "  \"sensitivityReplications\": 15,\n"
                + "  \"gridReplications\": 15,\n"
                + "  \"analyticalReplications\": 15,\n"
                + "  \"seedStart\": 1,\n"
                + "  \"commonRandomNumbers\": true,\n"
                + "  \"arrivalDistribution\": \"piecewise homogeneous Poisson\",\n"
                + "  \"serviceDistribution\": \"exponential\",\n"
                + "  \"horizonSeconds\": " + f(c.horizonSeconds) + ",\n"
                + "  \"drain\": \"freeze ready capacity, cancel pending startups, complete or timeout accepted work\",\n"
                + "  \"costWindow\": \"[0,horizonSeconds]; active plus pending instance time\",\n"
                + "  \"utilizationWindow\": \"[0,horizonSeconds]; busy time divided by active-server time\",\n"
                + "  \"successDenominator\": \"all offered requests\",\n"
                + "  \"responseStatistics\": \"completed requests only, including drained completions\",\n"
                + "  \"p95Method\": \"empirical quantile with linear interpolation, R type 7\",\n"
                + "  \"ciMethod\": \"two-sided Student t over independent replication estimates\",\n"
                + "  \"tieOrder\": \"horizon close, completion, startup, timeout, controller, snapshot, arrival; FIFO deadline <= now expires before dispatch\"\n"
                + "}\n";
    }
}
