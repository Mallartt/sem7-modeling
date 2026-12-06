import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.ToDoubleFunction;
import java.util.stream.Stream;

/** Additional service-time sensitivity experiment. Existing experiment outputs are read only. */
public class CloudServiceTimeExperiment {
    public static final double[] SERVICE_MEANS = {.125, .25, .5, 1.0};
    public static final int REPLICATIONS = 15;
    private static final double T95_DF14 = 2.144786688;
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
        final double mean, sd, se, low, high;
        Stats(double[] values) {
            double[] x = Arrays.stream(values).filter(Double::isFinite).toArray();
            n = x.length;
            if (n != REPLICATIONS) throw new IllegalStateException("Expected 15 finite replication estimates");
            mean = Arrays.stream(x).average().orElseThrow();
            double squares = 0;
            for (double value : x) squares += (value - mean) * (value - mean);
            sd = Math.sqrt(squares / (n - 1));
            se = sd / Math.sqrt(n);
            low = mean - T95_DF14 * se;
            high = mean + T95_DF14 * se;
        }
        String row() { return n + "," + f(mean) + "," + f(sd) + "," + f(se) + "," + f(low) + "," + f(high); }
    }

    public static void main(String[] args) throws Exception {
        Path root = (args.length > 0 ? Path.of(args[0]) : Path.of(".")).toAbsolutePath().normalize();
        Path results = root.resolve("results");
        Files.createDirectories(results);
        CloudSimulation.Config base = CloudExperiments.loadConfig(root.resolve("config.json"));
        Map<Path, String> originalHashes = originalHashes(results);
        Map<String, String> referenceRows = referenceRows(results.resolve("main_replications.csv"));
        List<List<CloudSimulation.RequestSpec>> baseTraces = new ArrayList<>();
        for (int seed = 1; seed <= REPLICATIONS; seed++) baseTraces.add(CloudSimulation.generateTrace(base, seed));
        StringBuilder raw = new StringBuilder("mean_service_seconds,service_rate_per_instance,")
                .append(CloudSimulation.summaryHeader()).append('\n');
        StringBuilder aggregate = new StringBuilder("mean_service_seconds,service_rate_per_instance,policy,metric,n,mean,sd,se,ci95_low,ci95_high\n");
        StringBuilder traceAudit = new StringBuilder("mean_service_seconds,seed,offered_count,arrival_sha256,unit_service_sha256,trace_sha256,sampled_service_mean_seconds,service_exceeds_slo\n");
        long expectedOfferedAcrossPolicies = 0;
        int completedRuns = 0, matchedReferenceRuns = 0;
        for (double serviceMean : SERVICE_MEANS) {
            CloudSimulation.Config c = base.copy();
            c.meanServiceSeconds = serviceMean;
            c.validate();
            Map<CloudSimulation.Policy, List<CloudSimulation.Summary>> groups = new LinkedHashMap<>();
            for (CloudSimulation.Policy policy : CloudSimulation.Policy.values()) groups.put(policy, new ArrayList<>());
            for (int seed = 1; seed <= REPLICATIONS; seed++) {
                List<CloudSimulation.RequestSpec> baselineTrace = baseTraces.get(seed - 1);
                List<CloudSimulation.RequestSpec> commonTrace = scaleService(baselineTrace, serviceMean / base.meanServiceSeconds);
                // The scaling must reproduce the engine's native random streams, not a separate demand model.
                verifyNativeTrace(commonTrace, CloudSimulation.generateTrace(c, seed));
                String arrivalHash = traceHash(commonTrace, serviceMean, 0);
                String unitHash = traceHash(commonTrace, serviceMean, 1);
                if (!arrivalHash.equals(traceHash(baselineTrace, base.meanServiceSeconds, 0)) ||
                        !unitHash.equals(traceHash(baselineTrace, base.meanServiceSeconds, 1)))
                    throw new IllegalStateException("Common random numbers differ across service means");
                traceAudit.append(f(serviceMean)).append(',').append(seed).append(',').append(commonTrace.size())
                        .append(',').append(arrivalHash).append(',').append(unitHash).append(',')
                        .append(traceHash(commonTrace, serviceMean, 2)).append(',')
                        .append(f(commonTrace.stream().mapToDouble(r -> r.serviceSeconds).average().orElseThrow())).append(',')
                        .append(commonTrace.stream().filter(r -> r.serviceSeconds > c.responseSloSeconds).count()).append('\n');
                for (CloudSimulation.Policy policy : CloudSimulation.Policy.values()) {
                    CloudSimulation simulation = new CloudSimulation(c, policy, seed, commonTrace);
                    simulation.finish();
                    CloudSimulationTest.verifyLogs(simulation);
                    CloudSimulation.Summary summary = simulation.summary();
                    if (summary.arrivals != commonTrace.size()) throw new IllegalStateException("Offered trace mismatch");
                    String row = CloudSimulation.summaryRow(summary);
                    if (serviceMean == base.meanServiceSeconds) {
                        String reference = referenceRows.get(policy + "," + seed);
                        if (!row.equals(reference)) throw new IllegalStateException("Reference point differs: " + policy + "," + seed);
                        matchedReferenceRuns++;
                    }
                    raw.append(f(serviceMean)).append(',').append(f(1 / serviceMean)).append(',').append(row).append('\n');
                    groups.get(policy).add(summary);
                    expectedOfferedAcrossPolicies += summary.arrivals;
                    completedRuns++;
                }
            }
            for (Map.Entry<CloudSimulation.Policy, List<CloudSimulation.Summary>> group : groups.entrySet()) {
                for (Map.Entry<String, ToDoubleFunction<CloudSimulation.Summary>> metric : METRICS.entrySet()) {
                    Stats stats = new Stats(group.getValue().stream().mapToDouble(metric.getValue()).toArray());
                    aggregate.append(f(serviceMean)).append(',').append(f(1 / serviceMean)).append(',')
                            .append(group.getKey()).append(',').append(metric.getKey()).append(',').append(stats.row()).append('\n');
                }
                Stats success = metricStats(group.getValue(), "success_rate");
                Stats cost = metricStats(group.getValue(), "instance_hours");
                Stats response = metricStats(group.getValue(), "p95_response_seconds");
                System.out.printf(Locale.ROOT, "mean=%.3f s policy=%s success=%.9f CI=[%.9f,%.9f] instance_hours=%.9f p95_response=%.9f%n",
                        serviceMean, group.getKey(), success.mean, success.low, success.high, cost.mean, response.mean);
            }
        }
        if (completedRuns != 240) throw new IllegalStateException("Wrong experiment count");
        write(results, "service_time_replications.csv", raw.toString());
        write(results, "service_time_aggregate.csv", aggregate.toString());
        write(results, "service_time_trace_audit.csv", traceAudit.toString());
        write(results, "service_time_experiment_manifest.json", manifest(base));
        StringBuilder preservation = new StringBuilder("path,sha256_before,sha256_after,unchanged\n");
        for (Map.Entry<Path, String> entry : originalHashes.entrySet()) {
            String after = sha(entry.getKey());
            boolean unchanged = entry.getValue().equals(after);
            preservation.append(root.relativize(entry.getKey()).toString().replace('\\', '/')).append(',')
                    .append(entry.getValue()).append(',').append(after).append(',').append(unchanged).append('\n');
            if (!unchanged) throw new IllegalStateException("Original experiment output changed: " + entry.getKey());
        }
        write(results, "service_time_preserved_original_results.csv", preservation.toString());
        String verification = "PASS: 240 additional actual simulation runs completed.\n"
                + "Design: four exponential service means {0.125,0.25,0.5,1.0} seconds x four policies x 15 seeds.\n"
                + "Seeds 1..15 have identical arrival times and normalized exponential service variates across all means.\n"
                + "Each point uses one pre-generated common trace for all four policies, including rejected requests.\n"
                + "Scaled traces were compared bit-for-bit to native CloudSimulation.generateTrace(config,seed).\n"
                + "Request logs, service intervals, waiting deadlines, snapshots and conservation checks passed for every run.\n"
                + "Reference mean=" + f(base.meanServiceSeconds) + " seconds matched " + matchedReferenceRuns
                + " original main experiment rows exactly.\n"
                + "Original experiment files retained with verified SHA256: " + originalHashes.size() + ".\n"
                + "Total offered request outcomes checked across new runs: " + expectedOfferedAcrossPolicies + ".\n"
                + "95% confidence intervals use replication estimates, sample SD, n=15 and t(14)=2.144786688.\n"
                + "Success denominator is all offered requests. Response and waiting statistics are conditional on completed requests.\n"
                + "Original 510 runs plus these 240 runs give 750 runs in the full experiment suite.\n";
        write(results, "service_time_run_verification.txt", verification);
        System.out.println("COMPLETE: " + completedRuns + " service-time runs; " + matchedReferenceRuns + " exact reference matches; original results preserved.");
    }

    private static List<CloudSimulation.RequestSpec> scaleService(List<CloudSimulation.RequestSpec> trace, double factor) {
        List<CloudSimulation.RequestSpec> scaled = new ArrayList<>(trace.size());
        for (CloudSimulation.RequestSpec r : trace) scaled.add(new CloudSimulation.RequestSpec(r.time, r.serviceSeconds * factor));
        return List.copyOf(scaled);
    }
    private static void verifyNativeTrace(List<CloudSimulation.RequestSpec> scaled, List<CloudSimulation.RequestSpec> nativeTrace) {
        if (scaled.size() != nativeTrace.size()) throw new IllegalStateException("Native trace lengths differ");
        for (int i = 0; i < scaled.size(); i++) {
            if (Double.doubleToLongBits(scaled.get(i).time) != Double.doubleToLongBits(nativeTrace.get(i).time) ||
                    Double.doubleToLongBits(scaled.get(i).serviceSeconds) != Double.doubleToLongBits(nativeTrace.get(i).serviceSeconds))
                throw new IllegalStateException("Native and scaled traces differ at request " + i);
        }
    }
    private static Stats metricStats(List<CloudSimulation.Summary> rows, String metric) {
        return new Stats(rows.stream().mapToDouble(METRICS.get(metric)).toArray());
    }
    private static String traceHash(List<CloudSimulation.RequestSpec> trace, double mean, int mode) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        ByteBuffer bytes = ByteBuffer.allocate(16);
        for (CloudSimulation.RequestSpec request : trace) {
            bytes.clear();
            if (mode == 0 || mode == 2) bytes.putLong(Double.doubleToLongBits(request.time));
            if (mode == 1) bytes.putLong(Double.doubleToLongBits(request.serviceSeconds / mean));
            if (mode == 2) bytes.putLong(Double.doubleToLongBits(request.serviceSeconds));
            digest.update(bytes.array(), 0, bytes.position());
        }
        return HexFormat.of().formatHex(digest.digest());
    }
    private static Map<String, String> referenceRows(Path csv) throws IOException {
        List<String> lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
        if (!lines.get(0).equals(CloudSimulation.summaryHeader())) throw new IllegalStateException("Original summary schema changed");
        Map<String, String> rows = new LinkedHashMap<>();
        for (int i = 1; i < lines.size(); i++) {
            String[] fields = lines.get(i).split(",", -1);
            if (fields.length > 1) rows.put(fields[0] + "," + fields[1], lines.get(i));
        }
        return rows;
    }
    private static Map<Path, String> originalHashes(Path results) throws Exception {
        Map<Path, String> hashes = new LinkedHashMap<>();
        for (String name : List.of("main_replications.csv", "main_aggregate.csv", "paired_effects.csv",
                "sensitivity_startup_replications.csv", "sensitivity_startup_aggregate.csv",
                "sensitivity_max_instances_replications.csv", "sensitivity_max_instances_aggregate.csv",
                "parameter_grid_replications.csv", "parameter_grid_aggregate.csv", "parameter_selection.csv",
                "parameter_selection.txt", "analytical_validation_replications.csv", "analytical_validation.csv",
                "trace_profile_validation.csv", "trace_seed1.csv", "experiment_manifest.json", "verification.txt")) {
            Path file = results.resolve(name);
            hashes.put(file, sha(file));
        }
        try (Stream<Path> files = Files.walk(results.resolve("representative_seed1"))) {
            for (Path file : files.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".csv")).sorted().toList())
                hashes.put(file, sha(file));
        }
        return hashes;
    }
    private static String sha(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }
    private static String f(double value) { return CloudSimulation.f(value); }
    private static void write(Path results, String filename, String text) throws IOException {
        Files.writeString(results.resolve(filename), text, StandardCharsets.UTF_8);
    }
    private static String manifest(CloudSimulation.Config base) {
        return "{\n"
                + "  \"experiment\": \"Exponential mean-service-time sensitivity\",\n"
                + "  \"meanServiceSeconds\": [0.125,0.25,0.5,1.0],\n"
                + "  \"serviceRatesPerInstance\": [8.0,4.0,2.0,1.0],\n"
                + "  \"policies\": [\"BASELINE\",\"AUTOSCALE\",\"THROTTLE\",\"COMBINED\"],\n"
                + "  \"replicationsPerPointAndPolicy\": 15,\n"
                + "  \"seeds\": [1,2,3,4,5,6,7,8,9,10,11,12,13,14,15],\n"
                + "  \"actualAdditionalRuns\": 240,\n"
                + "  \"fullSuiteRuns\": 750,\n"
                + "  \"horizonSeconds\": " + f(base.horizonSeconds) + ",\n"
                + "  \"referenceMeanServiceSeconds\": " + f(base.meanServiceSeconds) + ",\n"
                + "  \"commonRandomNumbers\": \"same arrival times and normalized exponential service variates across all means and policies\",\n"
                + "  \"controllerKnowsServiceMean\": true,\n"
                + "  \"otherParameters\": \"unchanged config.json values; waiting deadline and response SLO remain 2 seconds\",\n"
                + "  \"ciMethod\": \"two-sided Student t on 15 replication estimates; df=14; t=2.144786688\",\n"
                + "  \"successDenominator\": \"all offered requests\",\n"
                + "  \"responseStatistics\": \"completed requests, including drained completions\",\n"
                + "  \"originalOutputs\": \"read only and SHA256 checked\"\n"
                + "}\n";
    }
}
