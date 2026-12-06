import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Checks that presentation DTOs and logging observe, but never modify, model behavior. */
public class CloudPresentationAudit {
    private static final double[] CHECKPOINTS = {0, 10, 300, 360, 900, 1050, 1500, 1800};
    private static final String[] EXPORTS = {"summary.csv", "requests.csv", "snapshots.csv", "decisions.csv"};
    private static long checks;
    private static int verificationRuns, maximumRingSize;
    private static final Set<String> observedEdges = new LinkedHashSet<>();
    private static final List<String> boundaryTests = new ArrayList<>();

    private static final class Replay {
        final Map<Long, String> servers = new HashMap<>(), requests = new HashMap<>();
        final Map<Long, Long> serverRequest = new HashMap<>();
        CloudSimulation.VisualTransition last;
        double lastTime = Double.NEGATIVE_INFINITY;
        long transitions;
        void poll(CloudSimulation simulation) {
            List<CloudSimulation.VisualTransition> window = simulation.recentTransitions();
            check(window.size() <= 128, "journal capacity");
            maximumRingSize = Math.max(maximumRingSize, window.size());
            double previousTime = Double.NEGATIVE_INFINITY;
            for (CloudSimulation.VisualTransition t : window) {
                check(Double.isFinite(t.time) && t.time >= previousTime && t.time <= simulation.currentTime,
                        "monotonic window times within model time");
                previousTime = t.time;
            }
            int firstNew = 0;
            if (last != null) {
                int found = -1;
                for (int i = 0; i < window.size(); i++) if (window.get(i) == last) found = i;
                check(found >= 0, "event-by-event polling must not lose transitions through ring eviction");
                firstNew = found + 1;
            }
            for (int i = firstNew; i < window.size(); i++) {
                CloudSimulation.VisualTransition t = window.get(i);
                check(t.time >= lastTime, "full observed transition history is monotonic");
                lastTime = t.time;
                replay(t, simulation);
                transitions++;
            }
            if (!window.isEmpty()) last = window.get(window.size() - 1);
            verifyServers(simulation, this);
        }

        private void replay(CloudSimulation.VisualTransition t, CloudSimulation simulation) {
            String edge = t.objectType + ":" + t.from + "->" + t.to;
            observedEdges.add(edge);
            if (t.objectType.equals("Server")) {
                String previous = servers.getOrDefault(t.objectId, "CREATED");
                check(previous.equals(t.from), "server transition starts in the recorded current state");
                boolean valid = t.from.equals("CREATED") && (t.to.equals("IDLE") || t.to.equals("STARTING"))
                        || t.from.equals("STARTING") && (t.to.equals("IDLE") || t.to.equals("REMOVED"))
                        || t.from.equals("IDLE") && (t.to.equals("BUSY") || t.to.equals("REMOVED"))
                        || t.from.equals("BUSY") && t.to.equals("IDLE");
                check(valid, "valid server lifecycle edge: " + edge);
                check(!(t.from.equals("BUSY") && t.to.equals("REMOVED")), "busy server is never removed");
                if (t.to.equals("BUSY")) {
                    check(t.relatedId > 0 && requests.get(t.relatedId).equals("SERVICE"), "busy server references a service request");
                    check(!serverRequest.containsKey(t.objectId), "idle server had no request");
                    serverRequest.put(t.objectId, t.relatedId);
                } else if (t.from.equals("BUSY")) {
                    check(serverRequest.get(t.objectId) != null && serverRequest.get(t.objectId) == t.relatedId,
                            "completion releases the same request");
                    check(requests.get(t.relatedId).equals("COMPLETED"), "server release follows service completion");
                    serverRequest.remove(t.objectId);
                } else check(t.relatedId == 0, "non-service server edge has no request");
                if (t.to.equals("REMOVED")) check(!serverRequest.containsKey(t.objectId), "removed server is idle or still starting");
                servers.put(t.objectId, t.to);
            } else {
                check(t.objectType.equals("Request"), "known presentation object type");
                String previous = requests.getOrDefault(t.objectId, "CREATED");
                check(previous.equals(t.from), "request transition starts in the recorded current state");
                boolean valid = t.from.equals("CREATED") && t.to.equals("NEW")
                        || t.from.equals("NEW") && (t.to.equals("WAITING") || t.to.equals("SERVICE")
                        || t.to.equals("REJECTED_429") || t.to.equals("REJECTED_OVERFLOW"))
                        || t.from.equals("WAITING") && (t.to.equals("SERVICE") || t.to.equals("TIMEOUT"))
                        || t.from.equals("SERVICE") && t.to.equals("COMPLETED");
                check(valid, "valid request lifecycle edge: " + edge);
                check(!(t.from.equals("SERVICE") && t.to.equals("TIMEOUT")), "waiting deadline never cancels service");
                if (t.to.equals("SERVICE") || t.to.equals("COMPLETED")) check(t.relatedId > 0, "service transition names its server");
                else check(t.relatedId == 0, "non-service request transition has no server");
                check(t.objectId > 0 && t.objectId <= simulation.requests.size(), "transition names an existing request");
                requests.put(t.objectId, t.to);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = (args.length > 0 ? Path.of(args[0]) : Path.of(".")).toAbsolutePath().normalize();
        Path results = root.resolve("results");
        Files.createDirectories(results);
        CloudSimulation.Config config = CloudExperiments.loadConfig(root.resolve("config.json"));
        immutableDtoClass(CloudSimulation.ServerView.class);
        immutableDtoClass(CloudSimulation.VisualTransition.class);
        List<String> policyProofs = new ArrayList<>();
        for (CloudSimulation.Policy policy : CloudSimulation.Policy.values()) policyProofs.add(comparePair(results, config, policy));
        enableBoundaryTests();
        deterministicLifecycleTests();
        ringOverflowTest();
        for (String required : List.of("Server:CREATED->IDLE", "Server:CREATED->STARTING", "Server:STARTING->IDLE",
                "Server:IDLE->BUSY", "Server:BUSY->IDLE", "Server:IDLE->REMOVED", "Server:STARTING->REMOVED",
                "Request:CREATED->NEW", "Request:NEW->WAITING", "Request:NEW->SERVICE", "Request:WAITING->SERVICE",
                "Request:SERVICE->COMPLETED", "Request:WAITING->TIMEOUT", "Request:NEW->REJECTED_429",
                "Request:NEW->REJECTED_OVERFLOW")) check(observedEdges.contains(required), "required lifecycle edge covered: " + required);
        String json = "{\n"
                + "  \"passed\": true,\n"
                + "  \"seed\": 1,\n"
                + "  \"pairedPolicies\": 4,\n"
                + "  \"verificationSimulationRuns\": " + verificationRuns + ",\n"
                + "  \"verificationRunsCountedAsExperiments\": false,\n"
                + "  \"assertions\": " + checks + ",\n"
                + "  \"checkpointTimesSeconds\": [0,10,300,360,900,1050,1500,1800],\n"
                + "  \"maximumObservedJournalSize\": " + maximumRingSize + ",\n"
                + "  \"serverDtoAndJournalListsImmutable\": true,\n"
                + "  \"detachedSnapshotsRemainUnchanged\": true,\n"
                + "  \"fullSummaryExact\": true,\n"
                + "  \"allFourCsvExportsByteIdentical\": true,\n"
                + "  \"kernelSha256\": " + quote(sha(root.resolve("src/CloudSimulation.java"))) + ",\n"
                + "  \"policies\": [\n    " + String.join(",\n    ", policyProofs) + "\n  ],\n"
                + "  \"boundaryTests\": [" + boundaryTests.stream().map(CloudPresentationAudit::quote).reduce((a,b) -> a + "," + b).orElse("") + "],\n"
                + "  \"observedLifecycleEdges\": [" + observedEdges.stream().map(CloudPresentationAudit::quote).reduce((a,b) -> a + "," + b).orElse("") + "],\n"
                + "  \"scope\": \"Standalone Java presentation API verification; no GUI operations and no original experiment outputs overwritten\"\n"
                + "}\n";
        Files.writeString(results.resolve("presentation_audit.json"), json, StandardCharsets.UTF_8);
        System.out.println("PASS: presentation API audit; " + checks + " assertions, four logging on/off pairs, 16 byte-identical CSV comparisons, lifecycle coverage and ring limit 128.");
    }

    private static String comparePair(Path results, CloudSimulation.Config c, CloudSimulation.Policy policy) throws Exception {
        CloudSimulation loggingOff = new CloudSimulation(c, policy, 1);
        CloudSimulation loggingOn = new CloudSimulation(c, policy, 1);
        verificationRuns += 2;
        check(loggingOff.recentTransitions().isEmpty(), "logging disabled by default");
        loggingOn.enablePresentationLog();
        int initial = loggingOn.recentTransitions().size();
        loggingOn.enablePresentationLog();
        check(loggingOn.recentTransitions().size() == initial, "enabling twice is idempotent");
        List<CloudSimulation.ServerView> initialServers = loggingOn.serverViews();
        List<CloudSimulation.VisualTransition> initialJournal = loggingOn.recentTransitions();
        String serverSnapshot = serverSignature(initialServers), journalSnapshot = journalSignature(initialJournal);
        Replay replay = new Replay();
        replay.poll(loggingOn);
        long eventSteps = 0;
        for (double time : CHECKPOINTS) {
            check(time <= c.horizonSeconds, "checkpoint within configured horizon");
            while (loggingOn.nextEventTime() <= time) {
                loggingOn.advance(loggingOn.nextEventTime());
                replay.poll(loggingOn);
                eventSteps++;
            }
            if (loggingOn.currentTime < time) { loggingOn.advance(time); replay.poll(loggingOn); }
            loggingOff.advance(time);
            exactFields(loggingOn.state(), loggingOff.state(), "checkpoint state");
            check(loggingOff.recentTransitions().isEmpty(), "disabled journal stays empty");
            check(serverSignature(loggingOn.serverViews()).equals(serverSignature(loggingOff.serverViews())), "server DTOs match logging off");
            verifyRequestStates(loggingOn, replay);
            immutableList(loggingOn.serverViews());
            immutableList(loggingOn.recentTransitions());
            check(serverSignature(initialServers).equals(serverSnapshot), "previous ServerView snapshot stays unchanged");
            check(journalSignature(initialJournal).equals(journalSnapshot), "previous journal snapshot stays unchanged");
        }
        loggingOn.finish();
        replay.poll(loggingOn);
        loggingOff.finish();
        exactFields(loggingOn.summary(), loggingOff.summary(), "full Summary, exact field values");
        check(CloudSimulation.summaryRow(loggingOn.summary()).equals(CloudSimulation.summaryRow(loggingOff.summary())), "Summary CSV row exact");
        verifyRequestStates(loggingOn, replay);
        CloudSimulationTest.verifyLogs(loggingOn);
        CloudSimulationTest.verifyLogs(loggingOff);
        for (String phase : replay.requests.values()) check(isTerminal(phase), "request lifecycle reaches one terminal state");
        check(loggingOn.recentTransitions().size() == 128, "long run fills but never exceeds ring capacity");
        Path temp = Files.createTempDirectory(results, "presentation_api_exports_");
        Path on = temp.resolve("logging_on"), off = temp.resolve("logging_off");
        List<String> hashes = new ArrayList<>();
        try {
            loggingOn.export(on);
            loggingOff.export(off);
            for (String filename : EXPORTS) {
                Path onFile = on.resolve(filename), offFile = off.resolve(filename);
                check(Files.mismatch(onFile, offFile) == -1, "byte-identical logging on/off export: " + filename);
                hashes.add(quote(filename) + ":" + quote(sha(onFile)));
            }
        } finally {
            // Delete only explicitly named files and now-empty directories created by this audit.
            for (Path directory : List.of(on, off)) {
                for (String filename : EXPORTS) Files.deleteIfExists(directory.resolve(filename));
                Files.deleteIfExists(directory);
            }
            Files.deleteIfExists(temp);
        }
        System.out.println("Presentation pair " + policy + ": exact Summary/4 CSV exports; observed transitions=" + replay.transitions + ".");
        return "{\"policy\":" + quote(policy.toString()) + ",\"eventTimeSteps\":" + eventSteps
                + ",\"observedTransitions\":" + replay.transitions + ",\"requestLifecycles\":" + replay.requests.size()
                + ",\"serverLifecycles\":" + replay.servers.size() + ",\"csvSha256\":{" + String.join(",", hashes) + "}}";
    }

    private static void verifyServers(CloudSimulation simulation, Replay replay) {
        CloudSimulation.Snapshot snapshot = simulation.state();
        int ready = 0, starting = 0, busy = 0;
        Set<Long> busyRequests = new HashSet<>();
        List<CloudSimulation.ServerView> servers = simulation.serverViews();
        check(servers.size() == replay.servers.size(), "all server DTOs have a lifecycle");
        for (CloudSimulation.ServerView server : servers) {
            check(server.id > 0, "server id positive");
            check(server.phase.equals(replay.servers.get((long) server.id)), "ServerView phase equals replayed lifecycle");
            if (server.phase.equals("IDLE") || server.phase.equals("BUSY")) {
                ready++;
                check(server.status.equals("ACTIVE"), "ready server native status is ACTIVE");
            } else check(server.status.equals(server.phase), "starting/removed server native status agrees");
            if (server.phase.equals("STARTING")) starting++;
            if (server.phase.equals("BUSY")) {
                busy++;
                check(server.requestId > 0 && server.requestId <= simulation.requests.size(), "busy request exists");
                CloudSimulation.Request request = simulation.requests.get((int) server.requestId - 1);
                check(request.status.equals("SERVICE") && request.instanceId == server.id, "busy DTO and actual Request agree");
                check(busyRequests.add(server.requestId), "a request is on exactly one server");
                check(replay.serverRequest.get((long) server.id) == server.requestId, "DTO request id equals replayed assignment");
            } else check(server.requestId == 0 && !replay.serverRequest.containsKey((long) server.id), "non-busy DTO has no request");
        }
        check(ready == snapshot.active && starting == snapshot.pending && busy == snapshot.busy,
                "server DTO counts equal native active/pending/busy counts");
    }

    private static void verifyRequestStates(CloudSimulation simulation, Replay replay) {
        int busy = 0, waiting = 0;
        check(simulation.requests.size() == replay.requests.size(), "every request has a recorded lifecycle");
        for (CloudSimulation.Request request : simulation.requests) {
            check(request.status.equals(replay.requests.get(request.id)), "current Request equals replayed state");
            if (request.status.equals("SERVICE")) {
                busy++;
                check(replay.serverRequest.get((long) request.instanceId) == request.id, "service request is linked to its busy server");
            }
            if (request.status.equals("WAITING")) waiting++;
        }
        check(busy == simulation.state().busy && waiting == simulation.state().queue, "request counters agree with Snapshot");
    }

    private static void enableBoundaryTests() {
        CloudSimulation.Config c = tiny(4);
        CloudSimulation positiveTime = new CloudSimulation(c, CloudSimulation.Policy.BASELINE, 1, List.of());
        positiveTime.advance(.1);
        expectIllegalState(positiveTime::enablePresentationLog, "first enable after positive advance is rejected");
        CloudSimulation zeroTime = new CloudSimulation(c, CloudSimulation.Policy.BASELINE, 1,
                List.of(new CloudSimulation.RequestSpec(0, 1)));
        zeroTime.advance(0);
        check(zeroTime.state().busy == 1, "zero-time advance processed an arrival");
        expectIllegalState(zeroTime::enablePresentationLog, "first enable after zero-time event processing is rejected");
        boundaryTests.add("enable log only before advance, including zero-time event processing");
    }

    private static void deterministicLifecycleTests() {
        CloudSimulation.Config base = tiny(4);
        base.queueCapacity = 1;
        base.waitingDeadlineSeconds = 1;
        runLifecycleCase(base, CloudSimulation.Policy.BASELINE, List.of(
                new CloudSimulation.RequestSpec(0, 5), new CloudSimulation.RequestSpec(.1, .2),
                new CloudSimulation.RequestSpec(.2, .2), new CloudSimulation.RequestSpec(3.5, .2)));
        boundaryTests.add("overflow, queue timeout, long busy service and post-horizon drain");
        CloudSimulation.Config pending = tiny(4);
        pending.maxInstances = 3;
        pending.startupSeconds = 10;
        runLifecycleCase(pending, CloudSimulation.Policy.AUTOSCALE,
                List.of(new CloudSimulation.RequestSpec(.1, 10), new CloudSimulation.RequestSpec(.2, 1)));
        boundaryTests.add("pending startup cancellation at horizon uses STARTING to REMOVED");
        CloudSimulation.Config idle = tiny(4);
        idle.initialInstances = 2;
        idle.maxInstances = 2;
        idle.lowUtilization = .6;
        idle.cooldownSeconds = 0;
        runLifecycleCase(idle, CloudSimulation.Policy.AUTOSCALE, List.of(new CloudSimulation.RequestSpec(0, 10)));
        boundaryTests.add("scale-in removes an idle server while its peer remains busy");
        CloudSimulation.Config instant = tiny(4);
        instant.startupSeconds = 0;
        instant.maxInstances = 3;
        instant.waitingDeadlineSeconds = 20;
        runLifecycleCase(instant, CloudSimulation.Policy.AUTOSCALE, List.of(
                new CloudSimulation.RequestSpec(.1, 10), new CloudSimulation.RequestSpec(.2, 10), new CloudSimulation.RequestSpec(.3, 10)));
        boundaryTests.add("zero startup delay preserves CREATED to STARTING to IDLE to BUSY ordering");
    }

    private static void runLifecycleCase(CloudSimulation.Config c, CloudSimulation.Policy policy,
                                          List<CloudSimulation.RequestSpec> trace) {
        CloudSimulation simulation = new CloudSimulation(c, policy, 1, trace);
        verificationRuns++;
        simulation.enablePresentationLog();
        Replay replay = new Replay();
        replay.poll(simulation);
        while (simulation.nextEventTime() <= c.horizonSeconds) {
            simulation.advance(simulation.nextEventTime());
            replay.poll(simulation);
            verifyRequestStates(simulation, replay);
        }
        simulation.finish();
        replay.poll(simulation);
        verifyRequestStates(simulation, replay);
        CloudSimulationTest.verifyLogs(simulation);
        for (String phase : replay.requests.values()) check(isTerminal(phase), "deterministic request terminates");
    }

    private static void ringOverflowTest() {
        CloudSimulation.Config c = tiny(2);
        c.queueCapacity = 0;
        List<CloudSimulation.RequestSpec> burst = new ArrayList<>();
        for (int i = 0; i < 150; i++) burst.add(new CloudSimulation.RequestSpec(0, 1));
        CloudSimulation simulation = new CloudSimulation(c, CloudSimulation.Policy.BASELINE, 1, burst);
        verificationRuns++;
        simulation.enablePresentationLog();
        List<CloudSimulation.ServerView> initial = simulation.serverViews();
        simulation.advance(0);
        List<CloudSimulation.VisualTransition> window = simulation.recentTransitions();
        check(window.size() == 128, "a burst evicts oldest records at 128");
        check(window.get(window.size() - 1).objectId == 150 && window.get(window.size() - 1).to.equals("REJECTED_OVERFLOW"),
                "journal retains newest records after eviction");
        check(initial.get(0).phase.equals("IDLE") && initial.get(0).requestId == 0, "ServerView is detached from mutable Instance");
        immutableList(initial);
        immutableList(window);
        String retained = journalSignature(window);
        simulation.finish();
        check(journalSignature(window).equals(retained), "retained journal list is detached from the changing ring");
        double previous = Double.NEGATIVE_INFINITY;
        for (CloudSimulation.VisualTransition t : simulation.recentTransitions()) {
            check(t.time >= previous, "burst journal time monotonic");
            previous = t.time;
        }
        maximumRingSize = Math.max(maximumRingSize, simulation.recentTransitions().size());
        boundaryTests.add("150 simultaneous arrivals evict old journal records and retain exactly the newest 128");
    }

    private static CloudSimulation.Config tiny(double horizon) {
        CloudSimulation.Config c = new CloudSimulation.Config();
        c.horizonSeconds = horizon;
        c.meanServiceSeconds = 1;
        c.minInstances = c.initialInstances = 1;
        c.maxInstances = 3;
        c.monitorSeconds = 1;
        c.cooldownSeconds = 1;
        c.loadStarts = new double[]{0};
        c.loadRates = new double[]{0};
        return c;
    }
    private static boolean isTerminal(String state) {
        return state.equals("COMPLETED") || state.equals("TIMEOUT") || state.equals("REJECTED_429") || state.equals("REJECTED_OVERFLOW");
    }
    private static void immutableDtoClass(Class<?> type) {
        check(Modifier.isFinal(type.getModifiers()), "DTO class cannot be subclassed");
        for (Field field : type.getDeclaredFields()) if (!Modifier.isStatic(field.getModifiers())) {
            check(Modifier.isPublic(field.getModifiers()) && Modifier.isFinal(field.getModifiers()), "DTO fields are public final");
            check(field.getType().isPrimitive() || field.getType() == String.class, "DTO stores only immutable values");
        }
    }
    private static <T> void immutableList(List<T> values) {
        boolean rejected = false;
        try { values.add(null); } catch (UnsupportedOperationException expected) { rejected = true; }
        check(rejected, "DTO/journal list cannot be appended");
        if (!values.isEmpty()) {
            rejected = false;
            try { values.set(0, values.get(0)); } catch (UnsupportedOperationException expected) { rejected = true; }
            check(rejected, "DTO/journal list cannot be modified");
        }
    }
    private static void exactFields(Object a, Object b, String label) throws IllegalAccessException {
        check(a.getClass() == b.getClass(), label + " class");
        for (Field field : a.getClass().getFields()) if (!Modifier.isStatic(field.getModifiers()))
            check(java.util.Objects.equals(field.get(a), field.get(b)), label + " " + field.getName());
    }
    private static String serverSignature(List<CloudSimulation.ServerView> views) {
        StringBuilder text = new StringBuilder();
        for (CloudSimulation.ServerView view : views) text.append(view.id).append(':').append(view.status)
                .append(':').append(view.phase).append(':').append(view.requestId).append(';');
        return text.toString();
    }
    private static String journalSignature(List<CloudSimulation.VisualTransition> journal) {
        StringBuilder text = new StringBuilder();
        for (CloudSimulation.VisualTransition t : journal) text.append(Double.doubleToLongBits(t.time)).append(':')
                .append(t.objectType).append(':').append(t.objectId).append(':').append(t.from).append(':').append(t.to)
                .append(':').append(t.relatedId).append(';');
        return text.toString();
    }
    private static void expectIllegalState(Runnable action, String label) {
        boolean rejected = false;
        try { action.run(); } catch (IllegalStateException expected) { rejected = true; }
        check(rejected, label);
    }
    private static String sha(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }
    private static String quote(String text) { return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""; }
    private static void check(boolean condition, String label) {
        checks++;
        if (!condition) throw new AssertionError(label);
    }
}
