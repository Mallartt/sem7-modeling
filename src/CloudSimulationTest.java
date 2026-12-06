import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

/** Deterministic tests of semantics, exact boundaries, conservation, and paired input streams. */
public class CloudSimulationTest {
    private static int checks = 0;
    public static void main(String[] args) throws Exception {
        deadlineBeforeDispatch();
        fifoAndLateCompletion();
        drainAndCostWindow();
        continuousBucket();
        delayedStartupAndPending();
        idleOnlyScaleIn();
        commonTraceAndReproducibility();
        noArrivalsAndFractionalHorizon();
        runtimeServiceAndIsolation();
        runtimeBusyRetirement();
        runtimePendingCancellation();
        runtimeMinimumRestoration();
        runtimeAdmissionAndController();
        runtimeValidationAndNoOp();
        if (args.length > 0) unchangedRepresentativeExports(Path.of(args[0]));
        System.out.println("PASS: " + checks + " assertions; original semantics, runtime service/limits, safe retirement, independent settings and balances.");
    }

    private static CloudSimulation.Config tiny(double horizon) {
        CloudSimulation.Config c = new CloudSimulation.Config();
        c.horizonSeconds = horizon;
        c.meanServiceSeconds = 1;
        c.minInstances = 1;
        c.initialInstances = 1;
        c.maxInstances = 4;
        c.loadStarts = new double[]{0};
        c.loadRates = new double[]{1};
        return c;
    }
    private static CloudSimulation.RequestSpec r(double t, double service) {
        return new CloudSimulation.RequestSpec(t, service);
    }
    private static CloudSimulation run(CloudSimulation.Config c, CloudSimulation.Policy p,
                                       CloudSimulation.RequestSpec... trace) {
        CloudSimulation s = new CloudSimulation(c, p, 1, List.of(trace));
        s.finish();
        verifyLogs(s);
        return s;
    }
    private static void deadlineBeforeDispatch() {
        CloudSimulation.Config c = tiny(10);
        c.queueCapacity = 1;
        CloudSimulation s = run(c, CloudSimulation.Policy.BASELINE, r(0, 3), r(1, .25), r(1.1, .25));
        CloudSimulation.Summary x = s.summary();
        eq(x.arrivals, 3, "three arrivals");
        eq(x.completed, 1, "one completion");
        eq(x.timeouts, 1, "completion at deadline cannot rescue waiting request");
        eq(x.overflow, 1, "queue limit excludes in-service request");
        eq(x.lateSlo, 1, "running request can complete after its response SLO");
        near(s.requests.get(1).end, 3, "timeout occurs at the waiting deadline");
        near(x.busySeconds, 3, "busy integral");
        near(x.instanceSeconds, 10, "billable integral");
    }
    private static void fifoAndLateCompletion() {
        CloudSimulation.Config c = tiny(10);
        c.queueCapacity = 2;
        CloudSimulation s = run(c, CloudSimulation.Policy.BASELINE, r(0, 3), r(1, .2), r(1.1, .2));
        eq(s.summary().timeouts, 1, "first waiting deadline expires");
        near(s.requests.get(2).start, 3, "next FIFO request starts at completion");
        near(s.requests.get(2).responseSeconds(), 2.1, "response includes wait plus service");
        eq(s.summary().lateSlo, 2, "late response counted separately from timeout");
    }
    private static void drainAndCostWindow() {
        CloudSimulation.Config c = tiny(10);
        CloudSimulation s = new CloudSimulation(c, CloudSimulation.Policy.BASELINE, 1, List.of(r(9.5, 3)));
        s.advance(10);
        eq(s.summary().inSystem, 1, "summary does not implicitly drain");
        check(!s.summary().finished, "unfinished summary is marked");
        s.finish();
        near(s.currentTime, 12.5, "service drains after closure");
        near(s.summary().drainSeconds, 2.5, "separate drain duration");
        near(s.summary().instanceSeconds, 10, "drain is excluded from horizon cost");
        near(s.summary().busySeconds, .5, "drain is excluded from horizon utilization");
        eq(s.snapshots.size(), 11, "samples include both endpoints");
        near(s.snapshots.get(10).time, 10, "last sample at H");
        verifyLogs(s);
    }
    private static void continuousBucket() {
        CloudSimulation.Config c = tiny(3);
        c.admissionUtilization = 1;
        c.bucketTokensPerInstance = 1;
        CloudSimulation s = run(c, CloudSimulation.Policy.THROTTLE,
                r(0, .01), r(.25, .01), r(1, .01), r(1.5, .01), r(2, .01));
        eq(s.summary().accepted, 3, "continuous credit admits arrivals at exact integer times");
        eq(s.summary().rejected429, 2, "insufficient fractional credit rejects");
        near(s.state().tokens, 1, "credit never exceeds cap");
        check("REJECTED_429".equals(s.requests.get(1).status), "first fractional arrival rejected");
        check("COMPLETED".equals(s.requests.get(2).status), "exact replenishment boundary admitted");
    }
    private static void delayedStartupAndPending() {
        CloudSimulation.Config c = tiny(8);
        c.maxInstances = 3;
        c.monitorSeconds = 1;
        c.startupSeconds = 2;
        c.cooldownSeconds = 1;
        c.waitingDeadlineSeconds = 20;
        c.responseSloSeconds = 20;
        CloudSimulation s = run(c, CloudSimulation.Policy.AUTOSCALE,
                r(.1, 10), r(.2, 10), r(.3, 10));
        long outs = s.decisions.stream().filter(d -> "SCALE_OUT".equals(d.action)).count();
        eq(outs, 1, "pending instances prevent duplicate provisioning");
        eq(s.summary().maxPending, 2, "two delayed startups");
        eq(s.summary().maxActive, 3, "startup capacity bound");
        near(s.requests.get(1).start, 3, "queued work starts after startup delay");
        near(s.summary().instanceSeconds, 22, "pending startup time is billable");
        near(s.summary().activeCapacitySeconds, 18, "only ready capacity enters utilization");
        near(s.summary().busySeconds, 17.9, "three exact busy intervals");
        near(s.summary().drainSeconds, 5, "accepted queue drained with frozen capacity");

        c.startupSeconds = 20;
        CloudSimulation frozen = run(c, CloudSimulation.Policy.AUTOSCALE, r(.1, 10), r(.2, 10));
        eq(frozen.pendingInstances(), 0, "unfinished startups cancelled at H");
        eq(frozen.activeInstances(), 1, "no new capacity activated while draining");
        near(frozen.requests.get(1).start, 10.1, "drain dispatch uses frozen ready instance");
    }
    private static void idleOnlyScaleIn() {
        CloudSimulation.Config c = tiny(4);
        c.initialInstances = 2;
        c.maxInstances = 2;
        c.monitorSeconds = 1;
        c.lowUtilization = .60;
        c.lowWindows = 3;
        c.cooldownSeconds = 0;
        CloudSimulation s = run(c, CloudSimulation.Policy.AUTOSCALE, r(0, 15));
        eq(s.activeInstances(), 1, "idle instance removed after three low windows");
        eq(s.summary().completed, 1, "scale-in never cancels a busy request");
        near(s.requests.get(0).end, 15, "busy server survives scale-in");
        check(s.decisions.stream().anyMatch(d -> d.time == 3 && "SCALE_IN".equals(d.action)),
                "hysteresis decision occurs after three windows");
    }
    private static void commonTraceAndReproducibility() {
        CloudSimulation.Config c = new CloudSimulation.Config();
        List<CloudSimulation.RequestSpec> trace = CloudSimulation.generateTrace(c, 7);
        List<CloudSimulation.RequestSpec> same = CloudSimulation.generateTrace(c, 7);
        eq(trace.size(), same.size(), "same seed length");
        for (int i = 0; i < trace.size(); i++) {
            if (trace.get(i).time != same.get(i).time || trace.get(i).serviceSeconds != same.get(i).serviceSeconds)
                throw new AssertionError("Common trace mismatch at " + i);
        }
        checks++;
        long offered = -1;
        for (CloudSimulation.Policy p : CloudSimulation.Policy.values()) {
            CloudSimulation s = new CloudSimulation(c, p, 7, trace);
            s.finish();
            if (offered < 0) offered = s.summary().arrivals;
            eq(s.summary().arrivals, offered, "all policies receive same offered trace");
            eq(s.requests.size(), trace.size(), "service sampled for every rejected request too");
            verifyLogs(s);
        }
        CloudSimulation a = new CloudSimulation(c, CloudSimulation.Policy.COMBINED, 7, trace);
        CloudSimulation b = new CloudSimulation(c, CloudSimulation.Policy.COMBINED, 7, trace);
        a.finish(); b.finish();
        check(CloudSimulation.summaryRow(a.summary()).equals(CloudSimulation.summaryRow(b.summary())),
                "identical seed and policy reproduce every summary field");
        eq(a.decisions.size(), b.decisions.size(), "reproducible decision count");
    }
    private static void noArrivalsAndFractionalHorizon() {
        CloudSimulation.Config c = tiny(2.5);
        c.monitorSeconds = 1;
        c.loadRates = new double[]{0};
        CloudSimulation s = new CloudSimulation(c, CloudSimulation.Policy.COMBINED, 1);
        s.finish();
        eq(s.summary().arrivals, 0, "zero Poisson intensity");
        near(s.summary().instanceSeconds, 2.5, "empty model cost");
        near(s.latestSnapshot().time, 2.5, "fractional horizon sampled exactly");
        check(Double.isNaN(s.summary().successRate), "no-arrivals ratio undefined");
    }

    private static void runtimeServiceAndIsolation() {
        CloudSimulation.Config c = tiny(12);
        c.waitingDeadlineSeconds = 20;
        List<CloudSimulation.RequestSpec> trace = List.of(r(0, 3), r(.1, 2), r(.2, 1), r(4.1, 1));
        CloudSimulation s = new CloudSimulation(c, CloudSimulation.Policy.BASELINE, 1, trace);
        CloudSimulation untouched = new CloudSimulation(c, CloudSimulation.Policy.BASELINE, 1, trace);
        s.advance(.5);
        s.updateRuntimeSettings(2, 4);
        near(s.runtimeMeanServiceSeconds(), 2, "new runtime mean is visible immediately");
        near(s.config.meanServiceSeconds, 1, "configuration mean stays unchanged");
        near(untouched.runtimeMeanServiceSeconds(), 1, "other policy instance keeps its own settings");
        near(s.requests.get(0).serviceSeconds, 3, "running duration stays fixed");
        s.advance(3);
        near(s.requests.get(1).serviceSeconds, 4, "previously queued request uses new mean at start");
        s.updateRuntimeSettings(.5, 4);
        s.finish();
        untouched.finish();
        near(s.requests.get(0).end, 3, "running event was not rescheduled");
        near(s.requests.get(1).end, 7, "second running event keeps its earlier mean");
        near(s.requests.get(2).serviceSeconds, .5, "latest mean scales original demand, not an earlier scaling");
        near(s.requests.get(2).end, 7.5, "queued service is sequential");
        near(s.requests.get(3).end, 8, "later arrival also uses runtime mean");
        near(untouched.requests.get(1).serviceSeconds, 2, "common trace is not mutated across simulations");
        for (int i = 0; i < trace.size(); i++) {
            near(s.requests.get(i).traceServiceSeconds, trace.get(i).serviceSeconds, "original demand preserved");
            near(untouched.requests.get(i).serviceSeconds, trace.get(i).serviceSeconds, "independent duration preserved");
        }
        verifyLogs(s);
        verifyLogs(untouched);
    }

    private static void runtimeBusyRetirement() {
        CloudSimulation.Config c = tiny(8);
        c.minInstances = 2;
        c.initialInstances = 3;
        c.waitingDeadlineSeconds = 30;
        CloudSimulation s = new CloudSimulation(c, CloudSimulation.Policy.BASELINE, 1,
                List.of(r(0, 3), r(0, 4), r(0, 5), r(.1, .5), r(.2, .5)));
        s.enablePresentationLog();
        s.advance(.2);
        s.updateRuntimeSettings(1, 1);
        eq(s.runtimeServerLimit(), 1, "requested limit may be below configured minimum");
        eq(s.activeInstances(), 3, "busy servers are not removed on setting change");
        s.advance(3);
        eq(s.activeInstances(), 2, "first excess server retires at completion");
        check(Double.isNaN(s.requests.get(3).start), "retiring server cannot take queued work");
        s.advance(4);
        eq(s.activeInstances(), 1, "second excess server retires before dispatch");
        check(Double.isNaN(s.requests.get(3).start), "queue waits until retained server is free");
        s.finish();
        near(s.requests.get(3).start, 5, "retained server resumes FIFO work");
        near(s.summary().instanceSeconds, 15, "cost integrates delayed retirement, not requested limit");
        eq(s.summary().completed, 5, "all running and queued requests survive limit reduction");
        for (CloudSimulation.VisualTransition t : s.recentTransitions())
            check(!("Server".equals(t.objectType) && "BUSY".equals(t.from) && "REMOVED".equals(t.to)),
                    "presentation journal never removes a busy server");
        verifyLogs(s);
    }

    private static void runtimePendingCancellation() {
        CloudSimulation.Config c = tiny(15);
        c.minInstances = 2;
        c.initialInstances = 2;
        c.monitorSeconds = 1;
        c.startupSeconds = 5;
        c.cooldownSeconds = 0;
        c.waitingDeadlineSeconds = 30;
        CloudSimulation s = new CloudSimulation(c, CloudSimulation.Policy.AUTOSCALE, 1,
                List.of(r(0, 8), r(.1, 9), r(.2, .5), r(.3, .5)));
        s.advance(1);
        eq(s.pendingInstances(), 2, "controller has two pending startups");
        s.updateRuntimeSettings(1, 3);
        eq(s.pendingInstances(), 1, "only excess pending startup is cancelled");
        check(s.serverViews().get(2).phase.equals("STARTING") &&
                s.serverViews().get(3).phase.equals("REMOVED"), "earliest pending startup is retained");
        s.updateRuntimeSettings(1, 1);
        eq(s.pendingInstances(), 0, "all remaining excess startups cancelled");
        s.advance(6);
        eq(s.activeInstances(), 2, "stale startup events cannot reactivate cancelled instances");
        eq(s.pendingInstances(), 0, "monitor honors reduced limit while excess busy servers drain");
        s.finish();
        eq(s.activeInstances(), 1, "drained model converges to runtime limit");
        verifyLogs(s);
    }

    private static void runtimeMinimumRestoration() {
        for (CloudSimulation.Policy policy : CloudSimulation.Policy.values()) {
            CloudSimulation.Config c = tiny(8);
            c.minInstances = 2;
            c.initialInstances = 3;
            c.startupSeconds = 2;
            int restored = policy == CloudSimulation.Policy.AUTOSCALE || policy == CloudSimulation.Policy.COMBINED
                    ? c.minInstances : c.initialInstances;
            CloudSimulation s = new CloudSimulation(c, policy, 1, List.of());
            s.advance(.5);
            s.updateRuntimeSettings(1, 1);
            eq(s.activeInstances(), 1, "idle server removed immediately: " + policy);
            s.advance(1);
            s.updateRuntimeSettings(1, 4);
            eq(s.activeInstances(), 1, "restoration does not skip startup delay: " + policy);
            eq(s.pendingInstances(), restored - 1, "policy-specific minimum restored: " + policy);
            int decisions = s.decisions.size();
            s.updateRuntimeSettings(1, 4);
            eq(s.decisions.size(), decisions, "identical settings do not duplicate action");
            s.advance(2.99);
            eq(s.activeInstances(), 1, "restoration is not early");
            s.advance(3);
            eq(s.activeInstances(), restored, "normal startup completes at exact time: " + policy);
            eq(s.pendingInstances(), 0, "restored capacity no longer pending");
            s.finish();
            eq(s.activeInstances(), restored, "restoration respects policy-specific target: " + policy);
            verifyLogs(s);
        }
        CloudSimulation.Config c = tiny(2);
        c.initialInstances = 2;
        c.startupSeconds = 0;
        CloudSimulation s = new CloudSimulation(c, CloudSimulation.Policy.BASELINE, 1, List.of());
        s.updateRuntimeSettings(1, 1);
        s.updateRuntimeSettings(1, 4);
        eq(s.activeInstances(), 2, "zero startup restores fixed policy immediately");
        eq(s.pendingInstances(), 0, "zero startup leaves no pending work");
        s.finish();
        verifyLogs(s);

        c = tiny(3);
        c.minInstances = 2;
        c.initialInstances = 2;
        c.startupSeconds = 5;
        s = new CloudSimulation(c, CloudSimulation.Policy.AUTOSCALE, 1, List.of(r(0, 5)));
        s.advance(.5);
        s.updateRuntimeSettings(1, 1);
        s.advance(1);
        s.updateRuntimeSettings(1, 4);
        eq(s.pendingInstances(), 1, "restoration can still be pending at H");
        s.finish();
        eq(s.pendingInstances(), 0, "H cancels pending restoration");
        eq(s.activeInstances(), 1, "drain freezes available capacity below restored minimum");
        near(s.requests.get(0).end, 5, "H cancellation does not interrupt running service");
        verifyLogs(s);
    }

    private static void runtimeAdmissionAndController() {
        CloudSimulation.Config c = tiny(4);
        c.minInstances = 2;
        c.initialInstances = 2;
        c.admissionUtilization = 1;
        c.bucketTokensPerInstance = 1;
        CloudSimulation s = new CloudSimulation(c, CloudSimulation.Policy.THROTTLE, 1,
                List.of(r(0, .01), r(0, .01), r(.5, .01), r(1, .01), r(2, .01)));
        s.advance(0);
        s.updateRuntimeSettings(2, 1);
        s.advance(1);
        near(s.state().tokens, .5, "continuous token rate uses new mean and eligible server limit");
        s.finish();
        eq(s.summary().accepted, 3, "new token rate admits only after sufficient continuous credit");
        eq(s.summary().rejected429, 2, "partial new credit rejects arrivals");
        near(s.requests.get(0).end, .01, "in-service throttled request keeps old duration");
        near(s.requests.get(4).serviceSeconds, .02, "later admitted request uses new mean");
        verifyLogs(s);

        c = tiny(5);
        c.monitorSeconds = 1;
        c.startupSeconds = 0;
        c.waitingDeadlineSeconds = 20;
        s = new CloudSimulation(c, CloudSimulation.Policy.AUTOSCALE, 1, List.of(r(0, 5), r(.1, 5)));
        s.advance(.5);
        s.updateRuntimeSettings(.25, 3);
        s.advance(1);
        CloudSimulation.Decision monitor = s.decisions.get(s.decisions.size() - 1);
        eq(monitor.desiredInstances, 1, "monitor offered-load target uses runtime service mean");
        eq(s.activeInstances(), 2, "high utilization still requires at least one additional server");
        near(s.requests.get(1).serviceSeconds, 1.25, "new server uses scaled common demand");
        s.finish();
        verifyLogs(s);
    }

    private static void runtimeValidationAndNoOp() {
        CloudSimulation.Config c = tiny(3);
        List<CloudSimulation.RequestSpec> trace = List.of(r(0, .5), r(.1, 2));
        CloudSimulation s = new CloudSimulation(c, CloudSimulation.Policy.COMBINED, 1, trace);
        CloudSimulation same = new CloudSimulation(c, CloudSimulation.Policy.COMBINED, 1, trace);
        for (double invalid : new double[]{0, -1, Double.NaN, Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY, Double.MIN_VALUE, Double.MAX_VALUE})
            expect(IllegalArgumentException.class, () -> s.updateRuntimeSettings(invalid, 2), "invalid mean rejected");
        for (int invalid : new int[]{0, -1, 5})
            expect(IllegalArgumentException.class, () -> s.updateRuntimeSettings(1, invalid), "invalid limit rejected");
        near(s.runtimeMeanServiceSeconds(), 1, "failed validation is atomic for mean");
        eq(s.runtimeServerLimit(), 4, "failed validation is atomic for limit");
        eq(s.decisions.size(), 0, "failed validation adds no action");
        s.advance(.5);
        s.updateRuntimeSettings(1, 4);
        s.finish();
        same.finish();
        check(CloudSimulation.summaryRow(s.summary()).equals(CloudSimulation.summaryRow(same.summary())),
                "no-op runtime update preserves complete static result");
        eq(s.decisions.size(), same.decisions.size(), "no-op update does not add decisions");
        expect(IllegalStateException.class, () -> s.updateRuntimeSettings(2, 2), "finished settings rejected");
        CloudSimulation closed = new CloudSimulation(c, CloudSimulation.Policy.BASELINE, 1, List.of());
        closed.advance(3);
        expect(IllegalStateException.class, () -> closed.updateRuntimeSettings(2, 2), "settings at H rejected before finish");
        CloudSimulation changed = new CloudSimulation(c, CloudSimulation.Policy.BASELINE, 1, List.of());
        changed.updateRuntimeSettings(2, 2);
        expect(IllegalStateException.class, changed::enablePresentationLog, "logging starts before settings changes");
        verifyLogs(s);
        verifyLogs(same);
    }

    /** Optional project-root argument checks 16 old CSVs without writing into saved results. */
    private static void unchangedRepresentativeExports(Path projectRoot) throws Exception {
        Path temporary = Files.createTempDirectory("cloud-runtime-export-check-");
        try {
            for (CloudSimulation.Policy policy : CloudSimulation.Policy.values()) {
                String name = policy.name().toLowerCase(java.util.Locale.ROOT);
                CloudSimulation s = new CloudSimulation(new CloudSimulation.Config(), policy, 1);
                s.finish();
                Path exported = temporary.resolve(name);
                s.export(exported);
                Path expected = projectRoot.resolve("results/representative_seed1").resolve(name);
                for (String file : new String[]{"summary.csv", "snapshots.csv", "decisions.csv", "requests.csv"})
                    check(Files.mismatch(expected.resolve(file), exported.resolve(file)) == -1,
                            "static CSV unchanged: " + name + "/" + file);
            }
        } finally {
            try (var files = Files.walk(temporary)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void expect(Class<? extends RuntimeException> type, Runnable operation, String message) {
        checks++;
        try { operation.run(); }
        catch (RuntimeException failure) {
            if (type.isInstance(failure)) return;
            throw new AssertionError(message + ": unexpected " + failure, failure);
        }
        throw new AssertionError(message + ": no exception");
    }

    public static void verifyLogs(CloudSimulation s) {
        s.assertInvariants();
        long arrivals = 0, completed = 0, timeout = 0, rejection = 0;
        for (CloudSimulation.Request r : s.requests) {
            arrivals++;
            check(r.arrival >= 0 && r.arrival < s.config.horizonSeconds, "arrival inside open interval");
            switch (r.status) {
                case "COMPLETED" -> {
                    completed++;
                    check(r.start >= r.arrival && r.start < r.deadline, "valid dispatch before deadline");
                    near(r.end - r.start, r.serviceSeconds, "full service demand completed");
                }
                case "TIMEOUT" -> {
                    timeout++;
                    near(r.end, r.deadline, "exact waiting expiration");
                    check(Double.isNaN(r.start), "timeout never interrupted service");
                }
                case "REJECTED_429", "REJECTED_OVERFLOW" -> rejection++;
                default -> throw new AssertionError("Nonterminal request after finish: " + r.status);
            }
        }
        eq(arrivals, completed + timeout + rejection, "terminal outcome conservation");
        for (CloudSimulation.Snapshot snapshot : s.snapshots) {
            eq(snapshot.arrivals, snapshot.completed + snapshot.timeouts + snapshot.rejected429
                    + snapshot.overflow + snapshot.queue + snapshot.busy, "snapshot conservation");
            check(snapshot.queue <= s.config.queueCapacity && snapshot.busy <= snapshot.active,
                    "snapshot capacity bounds");
        }
        for (CloudSimulation.Decision d : s.decisions)
            check(d.activeAfter + d.pendingAfter <= s.config.maxInstances, "controller respects max instances");
    }

    private static void eq(long actual, long expected, String message) {
        checks++;
        if (actual != expected) throw new AssertionError(message + ": " + actual + " != " + expected);
    }
    private static void near(double actual, double expected, String message) {
        checks++;
        if (!Double.isFinite(actual) || !Double.isFinite(expected) ||
                Math.abs(actual - expected) > 1e-8 * Math.max(1, Math.abs(expected)))
            throw new AssertionError(message + ": " + actual + " != " + expected);
    }
    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }
}
