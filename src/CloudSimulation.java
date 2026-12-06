import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.PriorityQueue;
import java.util.Random;

/**
 * Discrete-event model of one FIFO cloud application with identical single servers.
 * JDK-only, Java 17. The body can also be embedded as a static nested AnyLogic class.
 * All time values are seconds. No wall clock, threads, or external libraries are used.
 */
public class CloudSimulation {
    public enum Policy { BASELINE, AUTOSCALE, THROTTLE, COMBINED }

    public static class Config {
        public double horizonSeconds = 1800.0;
        public double meanServiceSeconds = 0.25;
        public int minInstances = 2;
        public int initialInstances = 2;
        public int maxInstances = 10;
        public int queueCapacity = 200;
        public double waitingDeadlineSeconds = 2.0;
        public double responseSloSeconds = 2.0;
        public double monitorSeconds = 10.0;
        public double targetUtilization = 0.75;
        public double lowUtilization = 0.30;
        public int lowWindows = 3;
        public double cooldownSeconds = 30.0;
        public double startupSeconds = 60.0;
        public double admissionUtilization = 0.85;
        public double bucketTokensPerInstance = 2.0;
        public double[] loadStarts = {0.0, 300.0, 900.0, 1050.0, 1500.0};
        public double[] loadRates = {5.0, 15.0, 32.0, 12.0, 5.0};

        public Config copy() {
            Config c = new Config();
            c.horizonSeconds = horizonSeconds;
            c.meanServiceSeconds = meanServiceSeconds;
            c.minInstances = minInstances;
            c.initialInstances = initialInstances;
            c.maxInstances = maxInstances;
            c.queueCapacity = queueCapacity;
            c.waitingDeadlineSeconds = waitingDeadlineSeconds;
            c.responseSloSeconds = responseSloSeconds;
            c.monitorSeconds = monitorSeconds;
            c.targetUtilization = targetUtilization;
            c.lowUtilization = lowUtilization;
            c.lowWindows = lowWindows;
            c.cooldownSeconds = cooldownSeconds;
            c.startupSeconds = startupSeconds;
            c.admissionUtilization = admissionUtilization;
            c.bucketTokensPerInstance = bucketTokensPerInstance;
            c.loadStarts = loadStarts.clone();
            c.loadRates = loadRates.clone();
            return c;
        }

        public void validate() {
            positive(horizonSeconds, "horizonSeconds");
            positive(meanServiceSeconds, "meanServiceSeconds");
            positive(waitingDeadlineSeconds, "waitingDeadlineSeconds");
            positive(responseSloSeconds, "responseSloSeconds");
            positive(monitorSeconds, "monitorSeconds");
            positive(bucketTokensPerInstance, "bucketTokensPerInstance");
            if (minInstances < 1 || initialInstances < minInstances ||
                    maxInstances < initialInstances || queueCapacity < 0 || lowWindows < 1)
                throw new IllegalArgumentException("Invalid instance, queue or hysteresis limits");
            if (!(targetUtilization > 0 && targetUtilization <= 1) ||
                    !(lowUtilization >= 0 && lowUtilization < targetUtilization) ||
                    !(admissionUtilization > 0 && admissionUtilization <= 1))
                throw new IllegalArgumentException("Invalid utilization thresholds");
            if (!Double.isFinite(startupSeconds) || startupSeconds < 0 ||
                    !Double.isFinite(cooldownSeconds) || cooldownSeconds < 0)
                throw new IllegalArgumentException("Startup and cooldown must be nonnegative");
            if (loadStarts.length == 0 || loadStarts.length != loadRates.length || loadStarts[0] != 0)
                throw new IllegalArgumentException("Load profile must start at zero");
            for (int i = 0; i < loadStarts.length; i++) {
                if (!Double.isFinite(loadStarts[i]) || !Double.isFinite(loadRates[i]) ||
                        loadRates[i] < 0 || loadStarts[i] < 0 ||
                        (i > 0 && loadStarts[i] <= loadStarts[i - 1]))
                    throw new IllegalArgumentException("Invalid piecewise Poisson profile");
            }
        }

        private static void positive(double value, String name) {
            if (!Double.isFinite(value) || value <= 0)
                throw new IllegalArgumentException(name + " must be positive and finite");
        }
    }

    /** Service demand is sampled before applying any policy, including rejected requests. */
    public static class RequestSpec {
        public final double time;
        public final double serviceSeconds;
        public RequestSpec(double time, double serviceSeconds) {
            this.time = time;
            this.serviceSeconds = serviceSeconds;
        }
    }

    public static class Request {
        public final long id;
        public final double arrival;
        /** Original demand from the common trace at Config.meanServiceSeconds. */
        public final double traceServiceSeconds;
        /** Actual duration, fixed at service start; unstarted requests retain the trace demand. */
        public double serviceSeconds;
        public final double deadline;
        public double start = Double.NaN;
        public double end = Double.NaN;
        public int instanceId = -1;
        public String status = "NEW";
        Request(long id, RequestSpec spec, double waitingDeadline) {
            this.id = id;
            arrival = spec.time;
            traceServiceSeconds = spec.serviceSeconds;
            serviceSeconds = spec.serviceSeconds;
            deadline = arrival + waitingDeadline;
        }
        public double waitSeconds() {
            if (!Double.isNaN(start)) return start - arrival;
            return "TIMEOUT".equals(status) ? end - arrival : 0.0;
        }
        public double responseSeconds() {
            return "COMPLETED".equals(status) ? end - arrival : Double.NaN;
        }
    }

    public static class Snapshot {
        public final double time;
        public final long arrivals, accepted, completed, rejected429, overflow, timeouts;
        public final long successWithinSlo, lateSlo;
        public final int queue, active, pending, busy;
        public final double util, offeredRate, tokens;
        Snapshot(CloudSimulation s) {
            time = s.currentTime;
            arrivals = s.arrivals;
            accepted = s.accepted;
            completed = s.completed;
            rejected429 = s.rejected429;
            overflow = s.overflow;
            timeouts = s.timeouts;
            successWithinSlo = s.successWithinSlo;
            lateSlo = s.lateSlo;
            queue = s.waitingCount;
            active = s.activeCount;
            pending = s.pendingCount;
            busy = s.busyCount;
            util = s.observedUtilization;
            offeredRate = s.observedOfferedRate;
            tokens = s.usesThrottling() ? s.tokens : Double.NaN;
        }
    }

    public static class Decision {
        public final double time, util, offeredRate;
        public final int queue, activeBefore, pendingBefore, activeAfter, pendingAfter;
        public final int desiredInstances, change;
        public final String action;
        Decision(double time, double util, double offeredRate, int queue,
                 int activeBefore, int pendingBefore, int activeAfter, int pendingAfter,
                 int desiredInstances, int change, String action) {
            this.time = time;
            this.util = util;
            this.offeredRate = offeredRate;
            this.queue = queue;
            this.activeBefore = activeBefore;
            this.pendingBefore = pendingBefore;
            this.activeAfter = activeAfter;
            this.pendingAfter = pendingAfter;
            this.desiredInstances = desiredInstances;
            this.change = change;
            this.action = action;
        }
    }

    public static class Summary {
        public final Policy policy;
        public final long seed;
        public final boolean finished;
        public final long arrivals, accepted, completed, rejected429, overflow, timeouts;
        public final long successWithinSlo, lateSlo, inSystem;
        public final int maxQueue, maxActive, maxPending;
        public final double successRate, rejectedRate, timeoutRate, lateSloRate;
        public final double meanResponseSeconds, p95ResponseSeconds;
        public final double meanWaitSeconds, p95WaitSeconds;
        public final double instanceSeconds, instanceHours, activeCapacitySeconds, busySeconds;
        public final double utilization, meanQueue, meanActiveInstances, drainSeconds;
        Summary(CloudSimulation s) {
            policy = s.policy;
            seed = s.seed;
            finished = s.finished;
            arrivals = s.arrivals;
            accepted = s.accepted;
            completed = s.completed;
            rejected429 = s.rejected429;
            overflow = s.overflow;
            timeouts = s.timeouts;
            successWithinSlo = s.successWithinSlo;
            lateSlo = s.lateSlo;
            inSystem = s.busyCount + s.waitingCount;
            maxQueue = s.maxQueue;
            maxActive = s.maxActive;
            maxPending = s.maxPending;
            successRate = ratio(successWithinSlo, arrivals);
            rejectedRate = ratio(rejected429 + overflow, arrivals);
            timeoutRate = ratio(timeouts, arrivals);
            lateSloRate = ratio(lateSlo, arrivals);
            double[] responses = new double[(int) completed];
            double[] waits = new double[(int) completed];
            int at = 0;
            for (Request r : s.requests) if ("COMPLETED".equals(r.status)) {
                responses[at] = r.responseSeconds();
                waits[at++] = r.waitSeconds();
            }
            meanResponseSeconds = mean(responses);
            p95ResponseSeconds = percentile(responses, 0.95);
            meanWaitSeconds = mean(waits);
            p95WaitSeconds = percentile(waits, 0.95);
            instanceSeconds = s.instanceSeconds;
            instanceHours = instanceSeconds / 3600.0;
            activeCapacitySeconds = s.activeCapacitySeconds;
            busySeconds = s.busySeconds;
            utilization = activeCapacitySeconds > 0 ? busySeconds / activeCapacitySeconds : 0;
            double observedSeconds = Math.min(s.currentTime, s.config.horizonSeconds);
            meanQueue = observedSeconds > 0 ? s.queueSeconds / observedSeconds : 0;
            meanActiveInstances = observedSeconds > 0 ? activeCapacitySeconds / observedSeconds : s.activeCount;
            drainSeconds = Math.max(0, s.currentTime - s.config.horizonSeconds);
        }
        private static double ratio(long a, long b) { return b == 0 ? Double.NaN : (double) a / b; }
        private static double mean(double[] x) {
            if (x.length == 0) return Double.NaN;
            double sum = 0;
            for (double v : x) sum += v;
            return sum / x.length;
        }
        /** Linear interpolation of the sorted empirical observations (R type 7). */
        private static double percentile(double[] x, double p) {
            if (x.length == 0) return Double.NaN;
            Arrays.sort(x);
            double position = (x.length - 1) * p;
            int lo = (int) Math.floor(position), hi = (int) Math.ceil(position);
            return x[lo] + (x[hi] - x[lo]) * (position - lo);
        }
    }

    private static class Instance {
        final int id;
        String status;
        Request request;
        Instance(int id, String status) { this.id = id; this.status = status; }
    }

    /** Read-only presentation view. IDLE/BUSY refine ACTIVE without changing its lifecycle. */
    public static final class ServerView {
        public final int id;
        public final String status, phase;
        public final long requestId;
        private ServerView(Instance instance) {
            id = instance.id;
            status = instance.status;
            phase = "ACTIVE".equals(status) ? (instance.request == null ? "IDLE" : "BUSY") : status;
            requestId = instance.request == null ? 0L : instance.request.id;
        }
    }

    /** Passive bounded presentation journal; it never schedules or changes model events. */
    public static final class VisualTransition {
        public final double time;
        public final String objectType, from, to;
        public final long objectId, relatedId;
        private VisualTransition(double time, String objectType, long objectId,
                                 String from, String to, long relatedId) {
            this.time = time; this.objectType = objectType; this.objectId = objectId;
            this.from = from; this.to = to; this.relatedId = relatedId;
        }
    }

    // Horizon closure precedes all other events at H. Otherwise the documented order is:
    // completions, startups, timeouts, controller, snapshots, arrivals. Sequence breaks ties.
    // Dispatch additionally expires deadlines <= now, so a completion at a waiting deadline
    // never saves an expired request. A service already in progress is never timed out.
    private static final int CLOSE = -1, COMPLETE = 0, STARTUP = 1, TIMEOUT = 2;
    private static final int MONITOR = 3, SAMPLE = 4, ARRIVAL = 5;
    private static class Event {
        final double time;
        final int kind;
        final long sequence;
        final Request request;
        final Instance instance;
        Event(double time, int kind, long sequence, Request request, Instance instance) {
            this.time = time; this.kind = kind; this.sequence = sequence;
            this.request = request; this.instance = instance;
        }
    }

    public final Config config;
    public final Policy policy;
    public final long seed;
    public double currentTime = 0.0;
    public boolean finished = false;
    public final List<Snapshot> snapshots = new ArrayList<>();
    public final List<Decision> decisions = new ArrayList<>();
    public final List<Request> requests = new ArrayList<>();
    public final List<RequestSpec> trace;
    private final PriorityQueue<Event> calendar = new PriorityQueue<>(
            Comparator.comparingDouble((Event e) -> e.time)
                    .thenComparingInt(e -> e.kind).thenComparingLong(e -> e.sequence));
    private final ArrayDeque<Request> queue = new ArrayDeque<>();
    private final List<Instance> instances = new ArrayList<>();
    private long eventSequence = 0;
    private int arrivalIndex = 0, nextInstanceId = 1;
    private int activeCount = 0, pendingCount = 0, busyCount = 0, waitingCount = 0;
    private int maxQueue = 0, maxActive = 0, maxPending = 0, lowStreak = 0;
    private long arrivals = 0, accepted = 0, completed = 0, rejected429 = 0;
    private long overflow = 0, timeouts = 0, successWithinSlo = 0, lateSlo = 0;
    private long windowOffered = 0;
    private double instanceSeconds = 0, activeCapacitySeconds = 0, busySeconds = 0, queueSeconds = 0;
    private double windowBusy = 0, windowCapacity = 0;
    private double observedUtilization = 0, observedOfferedRate = 0;
    private double lastScaleAction = Double.NEGATIVE_INFINITY;
    private double tokens;
    private double runtimeMeanServiceSeconds;
    private int runtimeServerLimit;
    private double smallestTraceService = Double.POSITIVE_INFINITY, largestTraceService = 0;
    private boolean resourcesFrozen = false;
    private boolean presentationLogging = false;
    private boolean advanceCalled = false;
    private final ArrayDeque<VisualTransition> presentationTransitions = new ArrayDeque<>();

    public CloudSimulation(Config config, Policy policy, long seed) {
        this(config, policy, seed, generateTrace(config, seed));
    }

    /** An explicit common trace also supports deterministic boundary-condition tests. */
    public CloudSimulation(Config config, Policy policy, long seed, List<RequestSpec> trace) {
        config.validate();
        if (policy == null) throw new IllegalArgumentException("Policy is required");
        this.config = config.copy();
        this.policy = policy;
        this.seed = seed;
        runtimeMeanServiceSeconds = this.config.meanServiceSeconds;
        runtimeServerLimit = this.config.maxInstances;
        this.trace = List.copyOf(trace);
        double previous = -1;
        for (RequestSpec r : this.trace) {
            if (!Double.isFinite(r.time) || r.time < 0 || r.time >= config.horizonSeconds ||
                    r.time < previous || !Double.isFinite(r.serviceSeconds) || r.serviceSeconds <= 0)
                throw new IllegalArgumentException("Trace must be ordered, within [0,H), with positive service");
            previous = r.time;
            smallestTraceService = Math.min(smallestTraceService, r.serviceSeconds);
            largestTraceService = Math.max(largestTraceService, r.serviceSeconds);
        }
        for (int i = 0; i < config.initialInstances; i++) {
            instances.add(new Instance(nextInstanceId++, "ACTIVE"));
            activeCount++;
        }
        maxActive = activeCount;
        tokens = bucketCapacity();
        schedule(config.horizonSeconds, CLOSE, null, null);
        schedule(0.0, SAMPLE, null, null);
        if (config.monitorSeconds < config.horizonSeconds)
            schedule(config.monitorSeconds, MONITOR, null, null);
        scheduleNextArrival();
    }

    /** Independent streams; the entire trace is generated before any policy can reject. */
    public static List<RequestSpec> generateTrace(Config config, long seed) {
        config.validate();
        Random arrivalsRng = new Random(mix(seed ^ 0x243F6A8885A308D3L));
        Random serviceRng = new Random(mix(seed ^ 0x13198A2E03707344L));
        List<RequestSpec> trace = new ArrayList<>();
        for (int k = 0; k < config.loadStarts.length; k++) {
            double start = config.loadStarts[k];
            if (start >= config.horizonSeconds) break;
            double stop = k + 1 < config.loadStarts.length
                    ? Math.min(config.horizonSeconds, config.loadStarts[k + 1]) : config.horizonSeconds;
            double rate = config.loadRates[k];
            if (rate == 0) continue;
            double t = start;
            while (true) {
                t += exponential(arrivalsRng, 1.0 / rate);
                if (t >= stop) break;
                trace.add(new RequestSpec(t, exponential(serviceRng, config.meanServiceSeconds)));
            }
        }
        return List.copyOf(trace);
    }

    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
    private static double exponential(Random rng, double mean) {
        // nextDouble may be zero; 1-U is in (0,1], and zero duration is redrawn.
        double value;
        do { value = -mean * Math.log1p(-rng.nextDouble()); } while (value == 0);
        return value;
    }

    /** Advance exactly to a displayed model time in [0,H]; finish() performs the final drain. */
    public void advance(double targetSeconds) {
        if (!Double.isFinite(targetSeconds) || targetSeconds < currentTime - 1e-10)
            throw new IllegalArgumentException("Time must be finite and cannot go backwards");
        advanceCalled = true;
        if (finished) return;
        double target = Math.min(targetSeconds, config.horizonSeconds);
        while (!calendar.isEmpty() && calendar.peek().time <= target) {
            Event event = calendar.remove();
            advanceClock(event.time);
            process(event);
        }
        if (currentTime < target) advanceClock(target);
        assertInvariants();
    }

    /** Close arrivals and provisioning at H, cancel unfinished startups, then drain accepted work. */
    public void finish() {
        if (finished) return;
        advance(config.horizonSeconds);
        while (busyCount + waitingCount > 0) {
            if (calendar.isEmpty()) throw new IllegalStateException("Work remains without an event");
            Event event = calendar.remove();
            if (event.kind != COMPLETE && event.kind != TIMEOUT) continue;
            advanceClock(event.time);
            process(event);
        }
        finished = true;
        calendar.clear();
        assertInvariants();
    }

    public Summary summary() { return new Summary(this); }
    public Snapshot state() { return new Snapshot(this); }
    public Snapshot latestSnapshot() {
        return snapshots.isEmpty() ? state() : snapshots.get(snapshots.size() - 1);
    }
    public double nextEventTime() { return calendar.isEmpty() ? Double.POSITIVE_INFINITY : calendar.peek().time; }
    public int activeInstances() { return activeCount; }
    public int pendingInstances() { return pendingCount; }
    public int queueLength() { return waitingCount; }

    public double runtimeMeanServiceSeconds() { return runtimeMeanServiceSeconds; }
    public int runtimeServerLimit() { return runtimeServerLimit; }

    /**
     * Apply independent settings at the current model time, before H. Call advance(t) first
     * to apply them after all events at t. Config and the pre-generated trace stay unchanged.
     * New service starts, including queued work, use the new mean; running work is untouched.
     * maxServers is in [1, Config.maxInstances]. Excess startups are cancelled, idle servers
     * removed, and excess busy servers retire at completion before dispatching another job.
     * The getter returns the requested limit immediately, even while busy servers drain.
     */
    public void updateRuntimeSettings(double meanSeconds, int maxServers) {
        if (finished || resourcesFrozen || currentTime >= config.horizonSeconds)
            throw new IllegalStateException("Runtime settings cannot change at or after H");
        if (!Double.isFinite(meanSeconds) || meanSeconds <= 0)
            throw new IllegalArgumentException("meanSeconds must be positive and finite");
        if (maxServers < 1 || maxServers > config.maxInstances)
            throw new IllegalArgumentException("maxServers must be in [1, Config.maxInstances]");
        double scale = meanSeconds / config.meanServiceSeconds;
        if (!Double.isFinite(scale) || scale <= 0 || largestTraceService > 0 &&
                (!Double.isFinite(largestTraceService * scale) || smallestTraceService * scale <= 0 ||
                 !Double.isFinite(config.horizonSeconds + largestTraceService * scale)))
            throw new IllegalArgumentException("Scaled trace durations must be positive and finite");
        if (meanSeconds == runtimeMeanServiceSeconds && maxServers == runtimeServerLimit) return;

        int before = activeCount, pendingBefore = pendingCount;
        advanceCalled = true;
        runtimeMeanServiceSeconds = meanSeconds;
        runtimeServerLimit = maxServers;
        lowStreak = 0;
        int limit = effectiveServerLimit();
        // Keep the earliest pending startups when the new limit still needs some of them.
        for (int i = instances.size() - 1; i >= 0 && activeCount + pendingCount > limit; i--) {
            Instance instance = instances.get(i);
            if ("STARTING".equals(instance.status)) cancelStartup(instance);
        }
        while (activeCount > limit) {
            Instance idle = idleInstance();
            if (idle == null) break;
            removeIdle(idle);
        }
        int missing = effectiveMinimum() - activeCount - pendingCount;
        if (missing > 0) provision(missing);
        tokens = Math.min(tokens, bucketCapacity());
        int change = activeCount + pendingCount - before - pendingBefore;
        if (change != 0) lastScaleAction = currentTime;
        decisions.add(new Decision(currentTime, observedUtilization, observedOfferedRate, waitingCount,
                before, pendingBefore, activeCount, pendingCount, limit, change, "RUNTIME_SETTINGS"));
        dispatch();
        assertInvariants();
    }

    /** Immutable snapshots of actual server objects, including previously removed instances. */
    public List<ServerView> serverViews() {
        List<ServerView> result = new ArrayList<>(instances.size());
        for (Instance instance : instances) result.add(new ServerView(instance));
        return List.copyOf(result);
    }

    public void enablePresentationLog() {
        if (presentationLogging) return;
        if (advanceCalled) throw new IllegalStateException("Enable presentation log before advancing or changing settings");
        presentationLogging = true;
        for (Instance instance : instances)
            recordVisual("Server", instance.id, "CREATED", "IDLE", 0);
    }

    public List<VisualTransition> recentTransitions() { return List.copyOf(presentationTransitions); }

    private void recordVisual(String type, long id, String from, String to, long relatedId) {
        if (!presentationLogging) return;
        if (presentationTransitions.size() == 128) presentationTransitions.removeFirst();
        presentationTransitions.addLast(new VisualTransition(currentTime, type, id, from, to, relatedId));
    }

    private boolean usesScaling() { return policy == Policy.AUTOSCALE || policy == Policy.COMBINED; }
    private boolean usesThrottling() { return policy == Policy.THROTTLE || policy == Policy.COMBINED; }
    private int effectiveServerLimit() {
        return usesScaling() ? runtimeServerLimit : Math.min(config.initialInstances, runtimeServerLimit);
    }
    private int effectiveMinimum() {
        return Math.min(usesScaling() ? config.minInstances : config.initialInstances, runtimeServerLimit);
    }
    private int admissionInstances() { return Math.min(activeCount, effectiveServerLimit()); }
    private double bucketCapacity() { return config.bucketTokensPerInstance * admissionInstances(); }
    private double tokenRate() { return config.admissionUtilization * admissionInstances() / runtimeMeanServiceSeconds; }
    private void schedule(double time, int kind, Request request, Instance instance) {
        calendar.add(new Event(time, kind, eventSequence++, request, instance));
    }
    private void scheduleNextArrival() {
        if (arrivalIndex < trace.size()) schedule(trace.get(arrivalIndex).time, ARRIVAL, null, null);
    }

    private void advanceClock(double t) {
        if (t < currentTime - 1e-10) throw new IllegalStateException("Event calendar went backwards");
        double dt = t - currentTime;
        if (usesThrottling()) tokens = Math.min(bucketCapacity(), tokens + dt * tokenRate());
        double measuredDt = Math.max(0, Math.min(t, config.horizonSeconds)
                - Math.min(currentTime, config.horizonSeconds));
        // Provisioning time is billable. Utilization uses ready-server capacity only.
        instanceSeconds += measuredDt * (activeCount + pendingCount);
        activeCapacitySeconds += measuredDt * activeCount;
        busySeconds += measuredDt * busyCount;
        queueSeconds += measuredDt * waitingCount;
        windowCapacity += measuredDt * activeCount;
        windowBusy += measuredDt * busyCount;
        currentTime = t;
    }

    private void process(Event e) {
        switch (e.kind) {
            case CLOSE -> {
                resourcesFrozen = true;
                for (Instance instance : instances)
                    if ("STARTING".equals(instance.status)) cancelStartup(instance);
            }
            case COMPLETE -> onCompletion(e.request, e.instance);
            case STARTUP -> {
                if (!resourcesFrozen && "STARTING".equals(e.instance.status)) activate(e.instance);
            }
            case TIMEOUT -> {
                if ("WAITING".equals(e.request.status)) {
                    expire(e.request);
                    dispatch();
                }
            }
            case MONITOR -> onMonitor();
            case SAMPLE -> {
                snapshots.add(state());
                double next = currentTime + 1.0;
                if (next <= config.horizonSeconds) schedule(next, SAMPLE, null, null);
                else if (currentTime < config.horizonSeconds) schedule(config.horizonSeconds, SAMPLE, null, null);
            }
            case ARRIVAL -> onArrival();
            default -> throw new IllegalStateException("Unknown event");
        }
    }

    private void onArrival() {
        Request request = new Request(arrivalIndex + 1L, trace.get(arrivalIndex++), config.waitingDeadlineSeconds);
        requests.add(request);
        recordVisual("Request", request.id, "CREATED", "NEW", 0);
        arrivals++;
        windowOffered++;
        scheduleNextArrival();
        if (usesThrottling()) {
            if (tokens < 1.0 - 1e-12) {
                rejected429++;
                request.status = "REJECTED_429";
                request.end = currentTime;
                recordVisual("Request", request.id, "NEW", "REJECTED_429", 0);
                return;
            }
            tokens = Math.max(0, tokens - 1.0);
        }
        Instance idle = idleInstance();
        if (idle != null && waitingCount == 0) {
            accepted++;
            start(request, idle);
        } else if (waitingCount < config.queueCapacity) {
            accepted++;
            request.status = "WAITING";
            recordVisual("Request", request.id, "NEW", "WAITING", 0);
            queue.addLast(request);
            waitingCount++;
            maxQueue = Math.max(maxQueue, waitingCount);
            schedule(request.deadline, TIMEOUT, request, null);
            dispatch();
        } else {
            overflow++;
            request.status = "REJECTED_OVERFLOW";
            request.end = currentTime;
            recordVisual("Request", request.id, "NEW", "REJECTED_OVERFLOW", 0);
        }
    }

    private Instance idleInstance() {
        for (Instance instance : instances)
            if ("ACTIVE".equals(instance.status) && instance.request == null) return instance;
        return null;
    }

    private void start(Request request, Instance instance) {
        recordVisual("Request", request.id, request.status, "SERVICE", instance.id);
        recordVisual("Server", instance.id, "IDLE", "BUSY", request.id);
        request.status = "SERVICE";
        request.start = currentTime;
        request.instanceId = instance.id;
        // The equality branch preserves every original static-run floating-point result.
        request.serviceSeconds = runtimeMeanServiceSeconds == config.meanServiceSeconds
                ? request.traceServiceSeconds
                : request.traceServiceSeconds * (runtimeMeanServiceSeconds / config.meanServiceSeconds);
        instance.request = request;
        busyCount++;
        schedule(currentTime + request.serviceSeconds, COMPLETE, request, instance);
    }

    private void expire(Request request) {
        recordVisual("Request", request.id, request.status, "TIMEOUT", 0);
        request.status = "TIMEOUT";
        request.end = currentTime;
        waitingCount--;
        timeouts++;
    }

    private void dispatch() {
        while (true) {
            // Lazy removal avoids O(n) deletion of timed-out records inside the FIFO.
            while (!queue.isEmpty()) {
                Request first = queue.peekFirst();
                if (!"WAITING".equals(first.status)) queue.removeFirst();
                else if (first.deadline <= currentTime) { queue.removeFirst(); expire(first); }
                else break;
            }
            if (queue.isEmpty()) return;
            Instance idle = idleInstance();
            if (idle == null) return;
            Request next = queue.removeFirst();
            waitingCount--;
            start(next, idle);
        }
    }

    private void onCompletion(Request request, Instance instance) {
        if (!"SERVICE".equals(request.status) || instance.request != request)
            throw new IllegalStateException("Invalid completion");
        recordVisual("Request", request.id, "SERVICE", "COMPLETED", instance.id);
        recordVisual("Server", instance.id, "BUSY", "IDLE", request.id);
        request.status = "COMPLETED";
        request.end = currentTime;
        instance.request = null;
        busyCount--;
        completed++;
        if (request.responseSeconds() <= config.responseSloSeconds + 1e-12) successWithinSlo++;
        else lateSlo++;
        if (activeCount > effectiveServerLimit()) removeIdle(instance);
        dispatch();
    }

    private void cancelStartup(Instance instance) {
        instance.status = "REMOVED";
        pendingCount--;
        recordVisual("Server", instance.id, "STARTING", "REMOVED", 0);
    }

    private void removeIdle(Instance instance) {
        if (!"ACTIVE".equals(instance.status) || instance.request != null)
            throw new IllegalStateException("Only an idle server can be removed");
        instance.status = "REMOVED";
        recordVisual("Server", instance.id, "IDLE", "REMOVED", 0);
        activeCount--;
        tokens = Math.min(tokens, bucketCapacity());
    }

    private void provision(int count) {
        for (int i = 0; i < count; i++) {
            Instance instance = new Instance(nextInstanceId++, "STARTING");
            instances.add(instance);
            recordVisual("Server", instance.id, "CREATED", "STARTING", 0);
            pendingCount++;
            maxPending = Math.max(maxPending, pendingCount);
            if (config.startupSeconds == 0) activate(instance);
            else schedule(currentTime + config.startupSeconds, STARTUP, null, instance);
        }
    }

    private void activate(Instance instance) {
        recordVisual("Server", instance.id, "STARTING", "IDLE", 0);
        instance.status = "ACTIVE";
        pendingCount--;
        activeCount++;
        maxActive = Math.max(maxActive, activeCount);
        // Existing credit is preserved, and capped; new capacity is not an instant refill.
        tokens = Math.min(tokens, bucketCapacity());
        dispatch();
    }

    private void onMonitor() {
        observedUtilization = windowCapacity > 0 ? windowBusy / windowCapacity : 0;
        observedOfferedRate = windowOffered / config.monitorSeconds;
        windowBusy = 0;
        windowCapacity = 0;
        windowOffered = 0;
        int before = activeCount, pendingBefore = pendingCount;
        int desired = Math.max(Math.min(config.minInstances, runtimeServerLimit), (int) Math.ceil(
                observedOfferedRate * runtimeMeanServiceSeconds / config.targetUtilization));
        desired = Math.min(runtimeServerLimit, desired);
        int change = 0;
        String action = "OBSERVE";
        if (usesScaling() && !resourcesFrozen) {
            boolean high = observedUtilization > config.targetUtilization || waitingCount > 0;
            boolean low = observedUtilization < config.lowUtilization && waitingCount == 0 && pendingCount == 0;
            lowStreak = low ? lowStreak + 1 : 0;
            boolean cooled = currentTime - lastScaleAction >= config.cooldownSeconds - 1e-12;
            if (high) {
                lowStreak = 0;
                // Include pending requests in the target, so delayed startups are not duplicated.
                int target = Math.min(effectiveServerLimit(), Math.max(activeCount + 1, desired));
                int needed = target - activeCount - pendingCount;
                if (needed <= 0) action = pendingCount > 0 ? "HOLD_PENDING" : "HOLD_MAX";
                else if (!cooled) action = "HOLD_COOLDOWN";
                else {
                    change = needed;
                    provision(needed);
                    lastScaleAction = currentTime;
                    action = "SCALE_OUT";
                }
            } else if (lowStreak >= config.lowWindows && activeCount > effectiveMinimum()) {
                Instance idle = idleInstance();
                if (!cooled) action = "HOLD_COOLDOWN";
                else if (idle == null) action = "HOLD_BUSY";
                else {
                    removeIdle(idle);
                    lastScaleAction = currentTime;
                    lowStreak = 0;
                    change = -1;
                    action = "SCALE_IN";
                }
            } else action = "HOLD";
        }
        decisions.add(new Decision(currentTime, observedUtilization, observedOfferedRate, waitingCount,
                before, pendingBefore, activeCount, pendingCount, desired, change, action));
        double next = currentTime + config.monitorSeconds;
        if (next < config.horizonSeconds) schedule(next, MONITOR, null, null);
    }

    /** Cheap state checks at each public boundary; the experiment runner also checks every log. */
    public void assertInvariants() {
        if (arrivals != completed + timeouts + rejected429 + overflow + busyCount + waitingCount)
            throw new IllegalStateException("Arrival balance does not hold");
        if (accepted != completed + timeouts + busyCount + waitingCount)
            throw new IllegalStateException("Accepted-work balance does not hold");
        if (completed != successWithinSlo + lateSlo)
            throw new IllegalStateException("SLO balance does not hold");
        if (waitingCount < 0 || waitingCount > config.queueCapacity || busyCount < 0 ||
                busyCount > activeCount || activeCount < 1 ||
                activeCount + pendingCount > config.maxInstances || pendingCount < 0)
            throw new IllegalStateException("Resource bounds do not hold");
        if (!resourcesFrozen && activeCount + pendingCount < effectiveMinimum() ||
                activeCount + pendingCount > effectiveServerLimit() &&
                        (pendingCount != 0 || activeCount != busyCount))
            throw new IllegalStateException("Runtime capacity or deferred retirement does not hold");
        if (usesThrottling() && (tokens < -1e-10 || tokens > bucketCapacity() + 1e-10))
            throw new IllegalStateException("Token bucket bounds do not hold");
        if (busySeconds > activeCapacitySeconds + 1e-7 || finished && busyCount + waitingCount != 0)
            throw new IllegalStateException("Capacity or drain invariant does not hold");
    }

    public static String summaryHeader() {
        return "policy,seed,finished,arrivals,accepted,completed,rejected_429,overflow,timeouts,success_within_slo,late_slo,in_system,max_queue,max_active,max_pending,success_rate,rejected_rate,timeout_rate,late_slo_rate,mean_response_seconds,p95_response_seconds,mean_wait_seconds,p95_wait_seconds,instance_seconds,instance_hours,active_capacity_seconds,busy_seconds,utilization,mean_queue,mean_active_instances,drain_seconds";
    }
    public static String summaryRow(Summary s) {
        return String.join(",", s.policy.toString(), Long.toString(s.seed), Boolean.toString(s.finished),
                Long.toString(s.arrivals), Long.toString(s.accepted), Long.toString(s.completed),
                Long.toString(s.rejected429), Long.toString(s.overflow), Long.toString(s.timeouts),
                Long.toString(s.successWithinSlo), Long.toString(s.lateSlo), Long.toString(s.inSystem),
                Integer.toString(s.maxQueue), Integer.toString(s.maxActive), Integer.toString(s.maxPending),
                f(s.successRate), f(s.rejectedRate), f(s.timeoutRate), f(s.lateSloRate),
                f(s.meanResponseSeconds), f(s.p95ResponseSeconds), f(s.meanWaitSeconds), f(s.p95WaitSeconds),
                f(s.instanceSeconds), f(s.instanceHours), f(s.activeCapacitySeconds), f(s.busySeconds),
                f(s.utilization), f(s.meanQueue), f(s.meanActiveInstances), f(s.drainSeconds));
    }

    /** Export the completed model, never implicitly advance it while saving. */
    public void export(Path directory) throws IOException {
        if (!finished) throw new IllegalStateException("Call finish() before exporting final logs");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("summary.csv"), summaryHeader() + "\n" + summaryRow(summary()) + "\n", StandardCharsets.UTF_8);
        StringBuilder samples = new StringBuilder("time,arrivals,accepted,completed,rejected_429,overflow,timeouts,success_within_slo,late_slo,queue,active,pending,busy,util,offered_rate,tokens\n");
        for (Snapshot s : snapshots) samples.append(String.join(",", f(s.time), Long.toString(s.arrivals),
                Long.toString(s.accepted), Long.toString(s.completed), Long.toString(s.rejected429),
                Long.toString(s.overflow), Long.toString(s.timeouts), Long.toString(s.successWithinSlo),
                Long.toString(s.lateSlo), Integer.toString(s.queue), Integer.toString(s.active),
                Integer.toString(s.pending), Integer.toString(s.busy), f(s.util), f(s.offeredRate), f(s.tokens))).append('\n');
        Files.writeString(directory.resolve("snapshots.csv"), samples.toString(), StandardCharsets.UTF_8);
        StringBuilder actions = new StringBuilder("time,util,offered_rate,queue,active_before,pending_before,active_after,pending_after,desired_instances,change,action\n");
        for (Decision d : decisions) actions.append(String.join(",", f(d.time), f(d.util), f(d.offeredRate),
                Integer.toString(d.queue), Integer.toString(d.activeBefore), Integer.toString(d.pendingBefore),
                Integer.toString(d.activeAfter), Integer.toString(d.pendingAfter), Integer.toString(d.desiredInstances),
                Integer.toString(d.change), d.action)).append('\n');
        Files.writeString(directory.resolve("decisions.csv"), actions.toString(), StandardCharsets.UTF_8);
        StringBuilder log = new StringBuilder("id,arrival_seconds,service_seconds,deadline_seconds,start_seconds,end_seconds,instance_id,status,wait_seconds,response_seconds,slo_success\n");
        for (Request r : requests) log.append(String.join(",", Long.toString(r.id), f(r.arrival), f(r.serviceSeconds),
                f(r.deadline), f(r.start), f(r.end), Integer.toString(r.instanceId), r.status,
                f(r.waitSeconds()), f(r.responseSeconds()),
                Boolean.toString("COMPLETED".equals(r.status) && r.responseSeconds() <= config.responseSloSeconds + 1e-12))).append('\n');
        Files.writeString(directory.resolve("requests.csv"), log.toString(), StandardCharsets.UTF_8);
    }

    public static String f(double x) {
        return Double.isNaN(x) ? "" : String.format(Locale.ROOT, "%.9f", x);
    }
}
