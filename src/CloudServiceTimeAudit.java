import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Independent checks of the new CSV outputs without running additional simulations. */
public class CloudServiceTimeAudit {
    private static int checks;
    private static final double T95_DF14 = 2.144786688;
    private static class Row {
        final Map<String, String> values = new LinkedHashMap<>();
        String string(String key) {
            String result = values.get(key);
            if (result == null) throw new AssertionError("Missing CSV column: " + key);
            return result;
        }
        double number(String key) { return Double.parseDouble(string(key)); }
        long integer(String key) { return Long.parseLong(string(key)); }
        String key() { return string("policy") + "," + string("seed"); }
    }

    public static void main(String[] args) throws Exception {
        Path root = (args.length > 0 ? Path.of(args[0]) : Path.of(".")).toAbsolutePath().normalize();
        Path results = root.resolve("results");
        CloudSimulation.Config base = CloudExperiments.loadConfig(root.resolve("config.json"));
        List<Row> replications = csv(results.resolve("service_time_replications.csv"));
        List<Row> aggregates = csv(results.resolve("service_time_aggregate.csv"));
        List<Row> traces = csv(results.resolve("service_time_trace_audit.csv"));
        List<Row> preserved = csv(results.resolve("service_time_preserved_original_results.csv"));
        equal(replications.size(), 240, "additional replication count");
        equal(aggregates.size(), 4 * 4 * 22, "aggregate group and metric count");
        equal(traces.size(), 60, "input trace point/seed count");
        Map<String, Row> original = new HashMap<>();
        for (Row r : csv(results.resolve("main_replications.csv"))) original.put(r.key(), r);
        Map<String, List<Row>> groups = new LinkedHashMap<>();
        Map<String, Boolean> uniqueRuns = new HashMap<>();
        Map<Long, String> arrivalHashes = new HashMap<>(), unitHashes = new HashMap<>();
        int exactReferenceMatches = 0;
        for (Row row : replications) {
            double mean = row.number("mean_service_seconds");
            check(mean == .125 || mean == .25 || mean == .5 || mean == 1, "planned service mean");
            check(row.integer("seed") >= 1 && row.integer("seed") <= 15, "planned seed range");
            near(row.number("service_rate_per_instance"), 1 / mean, "reciprocal service rate");
            check(uniqueRuns.put(mean + "," + row.key(), true) == null, "no duplicate run");
            String groupKey = row.string("mean_service_seconds") + "," + row.string("policy");
            groups.computeIfAbsent(groupKey, ignored -> new ArrayList<>()).add(row);
            Row reference = original.get(row.key());
            check(reference != null, "original seed/policy exists");
            equal(row.integer("arrivals"), reference.integer("arrivals"), "same offered count across all service means");
            equal(row.integer("arrivals"), row.integer("completed") + row.integer("timeouts")
                    + row.integer("rejected_429") + row.integer("overflow"), "terminal request balance");
            equal(row.integer("accepted"), row.integer("completed") + row.integer("timeouts"), "accepted request balance");
            equal(row.integer("completed"), row.integer("success_within_slo") + row.integer("late_slo"), "SLO outcome partition");
            equal(row.integer("in_system"), 0, "all accepted requests drained");
            check(row.string("finished").equals("true"), "finished state");
            near(row.number("success_rate"), (double) row.integer("success_within_slo") / row.integer("arrivals"), "offered denominator for success");
            near(row.number("rejected_rate"), (double) (row.integer("rejected_429") + row.integer("overflow")) / row.integer("arrivals"), "rejected fraction");
            near(row.number("timeout_rate"), (double) row.integer("timeouts") / row.integer("arrivals"), "timeout fraction");
            near(row.number("late_slo_rate"), (double) row.integer("late_slo") / row.integer("arrivals"), "late fraction");
            near(row.number("success_rate") + row.number("rejected_rate") + row.number("timeout_rate") + row.number("late_slo_rate"), 1, "outcome fraction sum");
            near(row.number("instance_seconds"), row.number("instance_hours") * 3600, "instance cost units");
            near(row.number("utilization"), row.number("busy_seconds") / row.number("active_capacity_seconds"), "active utilization denominator");
            near(row.number("mean_active_instances") * base.horizonSeconds, row.number("active_capacity_seconds"), "ready capacity integral");
            check(row.number("busy_seconds") <= row.number("active_capacity_seconds") + 1e-6, "busy capacity bound");
            check(row.number("active_capacity_seconds") <= row.number("instance_seconds") + 1e-6, "pending startup is billable");
            check(row.integer("max_queue") <= base.queueCapacity && row.integer("max_active") <= base.maxInstances,
                    "queue and ready-instance limits");
            if (row.string("policy").equals("BASELINE") || row.string("policy").equals("THROTTLE"))
                near(row.number("instance_seconds"), base.initialInstances * base.horizonSeconds, "fixed-policy cost");
            if (mean == base.meanServiceSeconds) {
                for (String column : reference.values.keySet()) check(row.string(column).equals(reference.string(column)), "exact reference CSV field: " + column);
                exactReferenceMatches++;
            }
        }
        equal(groups.size(), 16, "four means by four policies");
        equal(exactReferenceMatches, 60, "exact original reference rows");
        for (List<Row> group : groups.values()) equal(group.size(), 15, "15 replications per point and policy");
        Map<String, Boolean> uniqueAggregates = new HashMap<>();
        for (Row row : aggregates) {
            String groupKey = row.string("mean_service_seconds") + "," + row.string("policy");
            String metric = row.string("metric");
            check(uniqueAggregates.put(groupKey + "," + metric, true) == null, "no duplicate aggregate");
            List<Row> group = groups.get(groupKey);
            check(group != null, "aggregate has replication group");
            equal(row.integer("n"), 15, "CI sample size");
            near(row.number("service_rate_per_instance"), 1 / row.number("mean_service_seconds"), "aggregate service rate");
            double mean = 0;
            for (Row r : group) mean += r.number(metric);
            mean /= group.size();
            double squared = 0;
            for (Row r : group) squared += Math.pow(r.number(metric) - mean, 2);
            double sd = Math.sqrt(squared / 14), se = sd / Math.sqrt(15), margin = T95_DF14 * se;
            near(row.number("mean"), mean, "recomputed mean: " + metric);
            near(row.number("sd"), sd, "recomputed sample SD: " + metric);
            near(row.number("se"), se, "recomputed standard error: " + metric);
            near(row.number("ci95_low"), mean - margin, "recomputed lower Student CI: " + metric);
            near(row.number("ci95_high"), mean + margin, "recomputed upper Student CI: " + metric);
        }
        for (Row row : traces) {
            double mean = row.number("mean_service_seconds");
            long seed = row.integer("seed");
            String firstArrival = arrivalHashes.putIfAbsent(seed, row.string("arrival_sha256"));
            String firstUnits = unitHashes.putIfAbsent(seed, row.string("unit_service_sha256"));
            check(firstArrival == null || firstArrival.equals(row.string("arrival_sha256")), "arrival hashes match across means");
            check(firstUnits == null || firstUnits.equals(row.string("unit_service_sha256")), "unit service hashes match across means");
            CloudSimulation.Config c = base.copy();
            c.meanServiceSeconds = mean;
            List<CloudSimulation.RequestSpec> trace = CloudSimulation.generateTrace(c, seed);
            equal(row.integer("offered_count"), trace.size(), "recreated native trace count");
            MessageDigest arrivalsDigest = MessageDigest.getInstance("SHA-256");
            MessageDigest unitsDigest = MessageDigest.getInstance("SHA-256");
            MessageDigest traceDigest = MessageDigest.getInstance("SHA-256");
            ByteBuffer binaryDouble = ByteBuffer.allocate(8);
            double sum = 0;
            long serviceOverSlo = 0;
            for (CloudSimulation.RequestSpec r : trace) {
                binaryDouble.clear().putDouble(r.time);
                arrivalsDigest.update(binaryDouble.array());
                traceDigest.update(binaryDouble.array());
                binaryDouble.clear().putDouble(r.serviceSeconds);
                traceDigest.update(binaryDouble.array());
                binaryDouble.clear().putDouble(r.serviceSeconds / mean);
                unitsDigest.update(binaryDouble.array());
                sum += r.serviceSeconds;
                if (r.serviceSeconds > c.responseSloSeconds) serviceOverSlo++;
            }
            check(row.string("arrival_sha256").equals(HexFormat.of().formatHex(arrivalsDigest.digest())), "independent arrival SHA256");
            check(row.string("unit_service_sha256").equals(HexFormat.of().formatHex(unitsDigest.digest())), "independent normalized service SHA256");
            check(row.string("trace_sha256").equals(HexFormat.of().formatHex(traceDigest.digest())), "independent full trace SHA256");
            near(row.number("sampled_service_mean_seconds"), sum / trace.size(), "sampled exponential service mean");
            equal(row.integer("service_exceeds_slo"), serviceOverSlo, "service-only SLO lower-tail count");
            for (Row replication : replications) if (replication.number("mean_service_seconds") == mean && replication.integer("seed") == seed)
                check(replication.integer("success_within_slo") <= trace.size() - serviceOverSlo,
                        "even zero waiting cannot rescue service times above SLO");
        }
        equal(arrivalHashes.size(), 15, "common trace seeds");
        equal(preserved.size(), 33, "original simulation files preserved");
        for (Row row : preserved) {
            check(row.string("unchanged").equals("true"), "preservation flag");
            check(row.string("sha256_before").equals(row.string("sha256_after")), "original before/after hash");
            String current = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(root.resolve(row.string("path")))));
            check(current.equals(row.string("sha256_before")), "original file still unchanged");
        }
        String result = "PASS: " + checks + " independent service-time CSV assertions.\n"
                + "240 rows, 16 mean/policy groups, exactly 15 seeds per group.\n"
                + "Recomputed 352 metric estimates and all Student-t confidence intervals from replication CSV values.\n"
                + "Recreated and independently hashed 60 offered arrival/service traces without running further simulations.\n"
                + "Arrival times and normalized service variates agree across every mean for each seed.\n"
                + "All request balances, SLO partitions, fractions, capacity bounds and cost-unit conversions hold.\n"
                + "All 60 reference rows at 0.25 seconds match the original main experiment exactly.\n"
                + "All 33 original simulation output files match their preserved SHA256 values.\n"
                + "Success counts never exceed the common input trace count with service time at most the 2-second SLO.\n"
                + "No additional simulation runs were performed by this independent audit.\n";
        Files.writeString(results.resolve("service_time_independent_audit.txt"), result, StandardCharsets.UTF_8);
        System.out.print(result);
    }

    private static List<Row> csv(Path path) throws IOException {
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        check(!lines.isEmpty(), "nonempty CSV");
        String[] header = lines.get(0).split(",", -1);
        List<Row> rows = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            if (lines.get(i).isBlank()) continue;
            String[] values = lines.get(i).split(",", -1);
            equal(values.length, header.length, "CSV field count");
            Row row = new Row();
            for (int k = 0; k < header.length; k++) row.values.put(header[k], values[k]);
            rows.add(row);
        }
        return rows;
    }
    private static void check(boolean value, String label) {
        checks++;
        if (!value) throw new AssertionError(label);
    }
    private static void equal(long actual, long expected, String label) {
        checks++;
        if (actual != expected) throw new AssertionError(label + ": " + actual + " != " + expected);
    }
    private static void near(double actual, double expected, String label) {
        checks++;
        if (!Double.isFinite(actual) || !Double.isFinite(expected) || Math.abs(actual - expected) > 3e-8 * Math.max(1, Math.abs(expected)))
            throw new AssertionError(label + ": " + actual + " != " + expected);
    }
}
