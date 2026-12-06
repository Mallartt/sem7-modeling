// Event priorities and tie breaking match src/CloudSimulation.java.
const CLOSE = -1, COMPLETE = 0, STARTUP = 1, TIMEOUT = 2;
const MONITOR = 3, SAMPLE = 4, ARRIVAL = 5;
const policies = ["BASELINE", "AUTOSCALE", "THROTTLE", "COMBINED"];

function mix64(value) {
  let z = BigInt.asUintN(64, value);
  z = BigInt.asUintN(64, (z ^ (z >> 30n)) * 0xbf58476d1ce4e5b9n);
  z = BigInt.asUintN(64, (z ^ (z >> 27n)) * 0x94d049bb133111ebn);
  return z ^ (z >> 31n);
}

// java.util.Random.nextDouble combines 26 bits and 27 bits from a 48-bit LCG.
function javaRandom(seed) {
  const multiplier = 0x5deece66dn;
  let state = BigInt.asUintN(48, seed ^ multiplier);
  function next(bits) {
    state = BigInt.asUintN(48, state * multiplier + 11n);
    return Number(state >> (48n - bits));
  }
  return () => (next(26n) * 134217728 + next(27n)) / 9007199254740992;
}

function exponential(random, mean) {
  let duration;
  do { duration = -mean * Math.log1p(-random()); } while (duration === 0);
  return duration;
}

export async function loadTrace(config = {}, seed = 1) {
  const {
    horizonSeconds = 1800, meanServiceSeconds = 0.25,
    loadStarts = [0, 300, 900, 1050, 1500], loadRates = [5, 15, 32, 12, 5]
  } = config;
  if (!Number.isFinite(horizonSeconds) || horizonSeconds <= 0 ||
      !Number.isFinite(meanServiceSeconds) || meanServiceSeconds <= 0 ||
      loadStarts.length !== loadRates.length || loadStarts[0] !== 0 ||
      loadStarts.some((v, i) => !Number.isFinite(v) || (i > 0 && v <= loadStarts[i - 1])) ||
      loadRates.some(v => !Number.isFinite(v) || v < 0)) {
    throw new RangeError("Некорректный профиль нагрузки");
  }
  const arrivals = javaRandom(mix64(BigInt(seed) ^ 0x243f6a8885a308d3n));
  const services = javaRandom(mix64(BigInt(seed) ^ 0x13198a2e03707344n));
  const trace = [];
  for (let i = 0; i < loadStarts.length && loadStarts[i] < horizonSeconds; i++) {
    const rate = loadRates[i];
    if (rate === 0) continue;
    const stop = Math.min(loadStarts[i + 1] ?? horizonSeconds, horizonSeconds);
    let time = loadStarts[i];
    while (true) {
      time += exponential(arrivals, 1 / rate);
      if (time >= stop) break;
      trace.push({ time, serviceSeconds: exponential(services, meanServiceSeconds) });
    }
  }
  return trace;
}

// Store earliest at the end; equal-priority events execute in insertion order.
class Calendar {
  events = [];
  put(event) {
    let left = 0, right = this.events.length;
    while (left < right) {
      const mid = Math.floor((left + right) / 2);
      const other = this.events[mid];
      if (other.time > event.time || (other.time === event.time && other.kind > event.kind)) {
        left = mid + 1;
      } else {
        right = mid;
      }
    }
    this.events.splice(left, 0, event);
  }
  peek() { return this.events.at(-1); }
  pop() { return this.events.pop(); }
}

class Simulation {
  constructor(config, trace, policy, durationRange) {
    this.c = config;
    this.trace = trace;
    this.durationRange = durationRange;
    this.scaling = policy === "AUTOSCALE" || policy === "COMBINED";
    this.throttling = policy === "THROTTLE" || policy === "COMBINED";
    this.mean = config.meanServiceSeconds;
    this.limit = config.maxInstances;
    this.time = 0;
    this.frozen = false;
    this.finished = false;
    this.arrivals = this.completed = this.within = 0;
    this.rejected429 = this.overflow = this.timeouts = 0;
    this.active = config.initialInstances;
    this.pending = this.busy = this.waiting = 0;
    this.windowOffered = this.windowCapacity = this.windowBusy = 0;
    this.lowStreak = 0;
    this.lastScale = -Infinity;
    this.servers = Array.from({ length: this.active }, () => ({ phase: "active", request: null }));
    this.tokens = this.bucketCapacity();
    this.queue = [];
    this.calendar = new Calendar();
    this.schedule(config.horizonSeconds, CLOSE);
    this.schedule(0, SAMPLE);
    if (config.monitorSeconds < config.horizonSeconds) this.schedule(config.monitorSeconds, MONITOR);
    this.scheduleArrival();
  }

  effectiveLimit() {
    return this.scaling ? this.limit : Math.min(this.c.initialInstances, this.limit);
  }
  minimum() {
    return Math.min(this.scaling ? this.c.minInstances : this.c.initialInstances, this.limit);
  }
  bucketCapacity() {
    return this.c.bucketTokensPerInstance * Math.min(this.active, this.effectiveLimit());
  }
  idle() {
    return this.servers.find(s => s.phase === "active" && !s.request);
  }
  schedule(time, kind, request = null, server = null) {
    this.calendar.put({ time, kind, request, server });
  }
  scheduleArrival() {
    if (this.arrivals < this.trace.length) this.schedule(this.trace[this.arrivals].time, ARRIVAL);
  }

  clock(time) {
    const dt = time - this.time;
    if (this.throttling) {
      const capacity = Math.min(this.active, this.effectiveLimit());
      const rate = this.c.admissionUtilization * capacity / this.mean;
      this.tokens = Math.min(this.bucketCapacity(), this.tokens + dt * rate);
    }
    const h = this.c.horizonSeconds;
    const measured = Math.max(0, Math.min(time, h) - Math.min(this.time, h));
    this.windowCapacity += measured * this.active;
    this.windowBusy += measured * this.busy;
    this.time = time;
  }

  start(request, server) {
    request.phase = "service";
    server.request = request;
    this.busy++;
    const duration = request.spec.serviceSeconds * (this.mean / this.c.meanServiceSeconds);
    this.schedule(this.time + duration, COMPLETE, request, server);
  }
  expire(request) {
    request.phase = "timeout";
    this.waiting--;
    this.timeouts++;
  }
  dispatch() {
    while (this.queue.length) {
      const first = this.queue[0];
      if (first.phase !== "waiting") {
        this.queue.shift();
      } else if (first.deadline <= this.time) {
        this.queue.shift();
        this.expire(first);
      } else {
        const server = this.idle();
        if (!server) return;
        this.queue.shift();
        this.waiting--;
        this.start(first, server);
      }
    }
  }

  onArrival() {
    const spec = this.trace[this.arrivals++];
    this.windowOffered++;
    this.scheduleArrival();
    if (this.throttling) {
      if (this.tokens < 1 - 1e-12) {
        this.rejected429++;
        return;
      }
      this.tokens = Math.max(0, this.tokens - 1);
    }
    const request = { spec, deadline: spec.time + this.c.waitingDeadlineSeconds, phase: "new" };
    const server = this.idle();
    if (server && this.waiting === 0) {
      this.start(request, server);
    } else if (this.waiting < this.c.queueCapacity) {
      request.phase = "waiting";
      this.queue.push(request);
      this.waiting++;
      this.schedule(request.deadline, TIMEOUT, request);
      this.dispatch();
    } else {
      this.overflow++;
    }
  }
  onComplete(request, server) {
    request.phase = "done";
    server.request = null;
    this.busy--;
    this.completed++;
    if (this.time - request.spec.time <= this.c.responseSloSeconds + 1e-12) this.within++;
    if (this.active > this.effectiveLimit()) this.removeIdle(server);
    this.dispatch();
  }
  removeIdle(server) {
    server.phase = "removed";
    this.active--;
    this.tokens = Math.min(this.tokens, this.bucketCapacity());
  }
  cancelStartup(server) {
    server.phase = "removed";
    this.pending--;
  }
  activate(server) {
    server.phase = "active";
    this.pending--;
    this.active++;
    this.tokens = Math.min(this.tokens, this.bucketCapacity());
    this.dispatch();
  }
  provision(count) {
    for (let i = 0; i < count; i++) {
      const server = { phase: "starting", request: null };
      this.servers.push(server);
      this.pending++;
      if (this.c.startupSeconds === 0) this.activate(server);
      else this.schedule(this.time + this.c.startupSeconds, STARTUP, null, server);
    }
  }

  onMonitor() {
    const c = this.c;
    const utilization = this.windowCapacity ? this.windowBusy / this.windowCapacity : 0;
    const rate = this.windowOffered / c.monitorSeconds;
    this.windowCapacity = this.windowBusy = this.windowOffered = 0;
    if (this.scaling && !this.frozen) {
      const high = utilization > c.targetUtilization || this.waiting > 0;
      const low = utilization < c.lowUtilization && !this.waiting && !this.pending;
      const cooled = this.time - this.lastScale >= c.cooldownSeconds - 1e-12;
      this.lowStreak = low ? this.lowStreak + 1 : 0;
      if (high) {
        this.lowStreak = 0;
        const desired = Math.max(this.minimum(), Math.ceil(rate * this.mean / c.targetUtilization));
        const target = Math.min(this.effectiveLimit(), Math.max(this.active + 1, desired));
        const needed = target - this.active - this.pending;
        if (needed > 0 && cooled) {
          this.provision(needed);
          this.lastScale = this.time;
        }
      } else if (this.lowStreak >= c.lowWindows && this.active > this.minimum() && cooled) {
        const idle = this.idle();
        if (idle) {
          this.removeIdle(idle);
          this.lastScale = this.time;
          this.lowStreak = 0;
        }
      }
    }
    const next = this.time + c.monitorSeconds;
    if (next < c.horizonSeconds) this.schedule(next, MONITOR);
  }
  process(event) {
    this.clock(event.time);
    switch (event.kind) {
      case CLOSE:
        this.frozen = true;
        for (const server of this.servers) if (server.phase === "starting") this.cancelStartup(server);
        break;
      case COMPLETE: this.onComplete(event.request, event.server); break;
      case STARTUP:
        if (!this.frozen && event.server.phase === "starting") this.activate(event.server);
        break;
      case TIMEOUT:
        if (event.request.phase === "waiting") {
          this.expire(event.request);
          this.dispatch();
        }
        break;
      case MONITOR: this.onMonitor(); break;
      case SAMPLE:
        // Accounting also advances at the integer-second samples of the Java model.
        if (this.time < this.c.horizonSeconds) this.schedule(Math.min(this.time + 1, this.c.horizonSeconds), SAMPLE);
        break;
      case ARRIVAL: this.onArrival(); break;
    }
  }
  advance(target) {
    if (this.finished) return;
    if (!Number.isFinite(target) || target < this.time - 1e-10) throw new RangeError("Недопустимое время модели");
    target = Math.min(target, this.c.horizonSeconds);
    while (this.calendar.peek()?.time <= target) this.process(this.calendar.pop());
    if (this.time < target) this.clock(target);
  }
  finish() {
    if (this.finished) return;
    this.advance(this.c.horizonSeconds);
    while (this.waiting + this.busy > 0) {
      const event = this.calendar.pop();
      if (event.kind === COMPLETE || event.kind === TIMEOUT) this.process(event);
    }
    this.finished = true;
    this.calendar.events.length = 0;
  }
  setSettings(mean, limit) {
    if (this.frozen || this.finished) throw new Error("Прогон уже завершён");
    if (!Number.isFinite(mean) || mean <= 0 || !Number.isInteger(limit) || limit < 1 || limit > this.c.maxInstances) {
      throw new RangeError("Проверьте время обработки и лимит серверов");
    }
    const scale = mean / this.c.meanServiceSeconds;
    const { min: shortest, max: longest } = this.durationRange;
    if (!Number.isFinite(scale) || scale <= 0 ||
        (longest > 0 && (shortest * scale <= 0 || !Number.isFinite(this.c.horizonSeconds + longest * scale)))) {
      throw new RangeError("Время обработки выходит за числовые пределы модели");
    }
    if (mean === this.mean && limit === this.limit) return;
    const before = this.active + this.pending;
    this.mean = mean;
    this.limit = limit;
    this.lowStreak = 0;
    const max = this.effectiveLimit();
    for (let i = this.servers.length - 1; i >= 0 && this.active + this.pending > max; i--) {
      if (this.servers[i].phase === "starting") this.cancelStartup(this.servers[i]);
    }
    while (this.active > max) {
      const idle = this.idle();
      if (!idle) break;
      this.removeIdle(idle);
    }
    this.provision(Math.max(0, this.minimum() - this.active - this.pending));
    this.tokens = Math.min(this.tokens, this.bucketCapacity());
    if (this.active + this.pending !== before) this.lastScale = this.time;
    this.dispatch();
  }
  state() {
    return {
      time: this.time, finished: this.finished, active: this.active, pending: this.pending,
      queue: this.waiting, busy: this.busy, arrivals: this.arrivals, completed: this.completed,
      rejected: this.rejected429 + this.overflow, rejected429: this.rejected429, overflow: this.overflow,
      timeouts: this.timeouts, successWithinSlo: this.within,
      slo: this.arrivals ? 100 * this.within / this.arrivals : 0, mean: this.mean, limit: this.limit
    };
  }
}

export function createRun(config, trace) {
  const durations = { min: Infinity, max: 0 };
  let previous = -1;
  for (const { time, serviceSeconds } of trace) {
    if (!Number.isFinite(time) || time < 0 || time < previous || time >= config.horizonSeconds ||
        !Number.isFinite(serviceSeconds) || serviceSeconds <= 0) {
      throw new RangeError("Некорректная последовательность запросов");
    }
    durations.min = Math.min(durations.min, serviceSeconds);
    durations.max = Math.max(durations.max, serviceSeconds);
    previous = time;
  }
  const simulations = new Map(policies.map(policy => [policy, new Simulation(config, trace, policy, durations)]));
  return {
    advance(time) { for (const sim of simulations.values()) sim.advance(time); },
    finish() { for (const sim of simulations.values()) sim.finish(); },
    setSettings(policy, mean, limit) { simulations.get(policy).setSettings(mean, limit); },
    getState(policy) { return simulations.get(policy).state(); }
  };
}
