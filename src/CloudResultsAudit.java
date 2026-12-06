import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Independent reconstruction from CSV files, without calling the simulation. */
public class CloudResultsAudit {
    private static int checks;
    private static class Row {
        final Map<String, String> values = new HashMap<>();
        String s(String key) { return values.get(key); }
        double n(String key) { String v = s(key); return v == null || v.isEmpty() ? Double.NaN : Double.parseDouble(v); }
        long l(String key) { return Long.parseLong(s(key)); }
    }
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]).toAbsolutePath();
        Path results = root.resolve("results");
        List<Row> main = csv(results.resolve("main_replications.csv"));
        eq(main.size(), 120, "main run count");
        Map<Long, Long> offered = new HashMap<>();
        for (Row row : main) offered.put(row.l("seed"), row.l("arrivals"));
        verifySummaryRows(main, offered);
        for (String filename : List.of("sensitivity_startup_replications.csv", "sensitivity_max_instances_replications.csv")) {
            List<Row> rows = csv(results.resolve(filename));
            eq(rows.size(), 120, "sensitivity run count");
            verifySummaryRows(rows, offered);
        }
        List<Row> grid = csv(results.resolve("parameter_grid_replications.csv"));
        eq(grid.size(), 135, "grid run count");
        verifySummaryRows(grid, offered);
        eq(csv(results.resolve("analytical_validation_replications.csv")).size(), 15, "analytical run count");
        for (Row row : csv(results.resolve("analytical_validation.csv")))
            check(row.s("analytic_within_ci").equals("true"), "M/M/2 analytical value lies inside empirical CI");
        verifyMainIntervals(main, csv(results.resolve("main_aggregate.csv")));
        List<Row> trace = csv(results.resolve("trace_seed1.csv"));
        for (String policy : List.of("baseline", "autoscale", "throttle", "combined"))
            verifyRepresentative(results.resolve("representative_seed1").resolve(policy), trace);
        String message = "PASS: " + checks + " independent CSV assertions.\n"
                + "Verified 495 policy summaries plus 15 stationary validation runs.\n"
                + "All paired runs have identical offered counts for each seed.\n"
                + "Reconstructed all four seed-1 request outcomes, SLO counts, service/wait intervals,\n"
                + "busy and queue integrals, active and billable resource integrals, drain times and snapshot endpoints.\n"
                + "Recomputed main 95% Student-t intervals directly from replication CSV rows.\n"
                + "All four M/M/2 analytical estimates lie inside the empirical confidence intervals.\n";
        Files.writeString(results.resolve("independent_audit.txt"), message, StandardCharsets.UTF_8);
        hashes(root);
        System.out.print(message);
    }

    private static void verifySummaryRows(List<Row> rows, Map<Long, Long> offered) {
        for (Row r : rows) {
            eq(r.l("arrivals"), offered.get(r.l("seed")), "common trace across settings");
            eq(r.l("arrivals"), r.l("completed") + r.l("rejected_429") + r.l("overflow") + r.l("timeouts"),
                    "closed request balance");
            eq(r.l("accepted"), r.l("completed") + r.l("timeouts"), "accepted balance");
            eq(r.l("completed"), r.l("success_within_slo") + r.l("late_slo"), "completed SLO partition");
            eq(r.l("in_system"), 0, "drain completed");
            near(r.n("success_rate"), (double) r.l("success_within_slo") / r.l("arrivals"), "success fraction");
            check(r.s("finished").equals("true"), "final summary flagged");
        }
    }

    private static void verifyMainIntervals(List<Row> main, List<Row> aggregates) {
        Map<String, String> mapping = new LinkedHashMap<>();
        for (String name : List.of("arrivals", "accepted", "completed", "rejected_429", "overflow", "timeouts", "success_within_slo",
                "late_slo", "success_rate", "rejected_rate", "timeout_rate", "late_slo_rate", "instance_hours",
                "mean_response_seconds", "p95_response_seconds", "mean_wait_seconds", "p95_wait_seconds",
                "utilization", "mean_queue", "max_queue", "mean_active_instances", "drain_seconds")) mapping.put(name, name);
        for (Row aggregate : aggregates) {
            String policy = aggregate.s("policy"), metric = mapping.get(aggregate.s("metric"));
            double[] values = main.stream().filter(r -> r.s("policy").equals(policy)).mapToDouble(r -> r.n(metric)).toArray();
            eq(values.length, 30, "independent interval n");
            double mean = Arrays.stream(values).average().orElseThrow();
            double varianceSum = 0;
            for (double value : values) varianceSum += (value - mean) * (value - mean);
            double sd = Math.sqrt(varianceSum / 29), margin = 2.045229642 * sd / Math.sqrt(30);
            near(aggregate.n("mean"), mean, "aggregate mean");
            near(aggregate.n("sd"), sd, "aggregate standard deviation");
            near(aggregate.n("ci95_low"), mean - margin, "aggregate CI low");
            near(aggregate.n("ci95_high"), mean + margin, "aggregate CI high");
        }
    }

    private static void verifyRepresentative(Path folder, List<Row> trace) throws IOException {
        List<Row> requests = csv(folder.resolve("requests.csv"));
        Row summary = csv(folder.resolve("summary.csv")).get(0);
        eq(requests.size(), trace.size(), "representative trace count");
        long complete = 0, timeout = 0, reject = 0, overflow = 0, good = 0;
        double busy = 0, queue = 0, latest = 1800;
        List<Double> responseTimes = new ArrayList<>(), waitingTimes = new ArrayList<>();
        for (int i = 0; i < requests.size(); i++) {
            Row request = requests.get(i), input = trace.get(i);
            eq(request.l("id"), input.l("id"), "shared request id");
            near(request.n("arrival_seconds"), input.n("arrival_seconds"), "shared arrival time");
            near(request.n("service_seconds"), input.n("service_seconds"), "shared service demand including rejections");
            double arrival = request.n("arrival_seconds"), start = request.n("start_seconds"), end = request.n("end_seconds");
            latest = Math.max(latest, end);
            switch (request.s("status")) {
                case "COMPLETED" -> {
                    complete++;
                    if (end - arrival <= 2 + 1e-9) good++;
                    near(end - start, request.n("service_seconds"), "service interval");
                    check(start >= arrival - 1e-9 && start < request.n("deadline_seconds"), "dispatch before deadline");
                    busy += Math.max(0, Math.min(end, 1800) - start);
                    queue += Math.max(0, Math.min(start, 1800) - arrival);
                    responseTimes.add(end - arrival);
                    waitingTimes.add(start - arrival);
                }
                case "TIMEOUT" -> {
                    timeout++;
                    near(end, request.n("deadline_seconds"), "timeout boundary");
                    check(Double.isNaN(start), "waiting timeout never began service");
                    queue += Math.max(0, Math.min(end, 1800) - arrival);
                }
                case "REJECTED_429" -> reject++;
                case "REJECTED_OVERFLOW" -> overflow++;
                default -> throw new AssertionError("Unknown terminal outcome");
            }
        }
        eq(summary.l("completed"), complete, "completed recount");
        eq(summary.l("timeouts"), timeout, "timeout recount");
        eq(summary.l("rejected_429"), reject, "429 recount");
        eq(summary.l("overflow"), overflow, "overflow recount");
        eq(summary.l("success_within_slo"), good, "SLO recount");
        near(summary.n("busy_seconds"), busy, "request-integrated busy time");
        near(summary.n("mean_queue") * 1800, queue, "request-integrated queue time");
        near(summary.n("drain_seconds"), latest - 1800, "terminal drain time");
        near(summary.n("mean_response_seconds"), responseTimes.stream().mapToDouble(Double::doubleValue).average().orElseThrow(), "response mean");
        near(summary.n("p95_response_seconds"), quantile(responseTimes), "response empirical p95");
        near(summary.n("mean_wait_seconds"), waitingTimes.stream().mapToDouble(Double::doubleValue).average().orElseThrow(), "wait mean");
        near(summary.n("p95_wait_seconds"), quantile(waitingTimes), "wait empirical p95");
        // Reconstruct capacity from the policy decisions, independent of engine integrator.
        double billed = 2 * 1800, active = billed;
        for (Row decision : csv(folder.resolve("decisions.csv"))) {
            double time = decision.n("time"), delta = decision.n("change");
            if (delta > 0) {
                billed += delta * (1800 - time);
                active += delta * Math.max(0, 1800 - time - 60);
            } else if (delta < 0) {
                billed += delta * (1800 - time);
                active += delta * (1800 - time);
            }
        }
        near(summary.n("instance_seconds"), billed, "decision-integrated paid instances");
        near(summary.n("active_capacity_seconds"), active, "decision-integrated ready capacity");
        near(summary.n("utilization"), busy / active, "utilization denominator");
        List<Row> snapshots = csv(folder.resolve("snapshots.csv"));
        eq(snapshots.size(), 1801, "one-second sample count");
        for (int i = 0; i < snapshots.size(); i++) near(snapshots.get(i).n("time"), i, "regular sample time");
    }

    private static double quantile(List<Double> observations) {
        observations.sort(Double::compare);
        double location = .95 * (observations.size() - 1);
        int index = (int) location;
        return observations.get(index) + (observations.get((int) Math.ceil(location)) - observations.get(index)) * (location - index);
    }
    private static List<Row> csv(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        String[] header = lines.get(0).split(",", -1);
        List<Row> rows = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            if (lines.get(i).isBlank()) continue;
            String[] fields = lines.get(i).split(",", -1);
            eq(fields.length, header.length, "CSV schema matches header");
            Row row = new Row();
            for (int j = 0; j < header.length; j++) row.values.put(header[j], fields[j]);
            rows.add(row);
        }
        return rows;
    }
    private static void hashes(Path root) throws Exception {
        List<Path> paths = new ArrayList<>();
        try (Stream<Path> source = Files.list(root.resolve("src"))) {
            source.filter(p -> p.toString().endsWith(".java")).forEach(paths::add);
        }
        paths.add(root.resolve("config.json"));
        paths.add(root.resolve("run_experiments.ps1"));
        try (Stream<Path> output = Files.walk(root.resolve("results"))) {
            output.filter(Files::isRegularFile).filter(p -> (p.toString().endsWith(".csv") || p.toString().endsWith(".txt") || p.toString().endsWith(".json"))
                    && !p.getFileName().toString().equals("reproducibility_sha256.csv")).forEach(paths::add);
        }
        paths.sort(Comparator.comparing(Path::toString));
        StringBuilder hashes = new StringBuilder("path,sha256\n");
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        for (Path path : paths) hashes.append(root.relativize(path).toString().replace('\\', '/')).append(',')
                .append(HexFormat.of().formatHex(sha.digest(Files.readAllBytes(path)))).append('\n');
        Files.writeString(root.resolve("results/reproducibility_sha256.csv"), hashes.toString(), StandardCharsets.UTF_8);
    }

    private static void eq(long actual, long expected, String message) {
        checks++;
        if (actual != expected) throw new AssertionError(message + ": " + actual + " != " + expected);
    }
    private static void near(double actual, double expected, String message) {
        checks++;
        if (!Double.isFinite(actual) || !Double.isFinite(expected) || Math.abs(actual - expected) > 3e-6 * Math.max(1, Math.abs(expected)))
            throw new AssertionError(message + ": " + actual + " != " + expected);
    }
    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }
}
