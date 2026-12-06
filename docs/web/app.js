import { createRun, loadTrace } from './engine.js';

const policies = [
  { key: 'BASELINE', name: 'Постоянные серверы', color: '#314d62', dash: [] },
  { key: 'AUTOSCALE', name: 'Автомасштабирование', color: '#00916f', dash: [7, 3] },
  { key: 'THROTTLE', name: 'Дросселирование', color: '#b76c12', dash: [2, 3] },
  { key: 'COMBINED', name: 'Совместный режим', color: '#8054a4', dash: [9, 3, 2, 3] }
];
const metrics = ['active', 'pending', 'queue', 'arrivals', 'completed', 'rejected', 'timeouts', 'slo'];
const byId = id => document.getElementById(id);
const integer = new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 0 });
const percentage = new Intl.NumberFormat('ru-RU', { minimumFractionDigits: 1, maximumFractionDigits: 1 });
const number = new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 3 });
const rows = new Map();
const sampleStep = 10;
let config, trace, run;
let time = 0, nextSample = sampleStep, lastFrame = 0, animation;
let phase = 'loading';
let samples = [];

function policyLabel(policy) {
  const node = document.createElement('span');
  node.className = 'policy-name';
  const dot = document.createElement('i');
  dot.className = 'dot';
  dot.style.setProperty('--dot', policy.color);
  node.append(dot, document.createTextNode(policy.name));
  return node;
}

for (const policy of policies) {
  const row = byId('comparison').insertRow();
  const heading = document.createElement('th');
  heading.scope = 'row';
  heading.append(policyLabel(policy));
  row.append(heading);
  rows.set(policy.key, metrics.map(() => {
    const cell = row.insertCell();
    cell.textContent = '·';
    return cell;
  }));
  byId('policy').add(new Option(policy.name, policy.key));
  const item = document.createElement('li');
  item.append(policyLabel(policy));
  byId('legend').append(item);
}

function sampleAt(t) {
  const states = policies.map(({ key }) => {
    const { queue, active } = run.getState(key);
    return { queue, active };
  });
  samples.push({ t, states });
}

function advanceTo(target) {
  while (nextSample <= target) {
    run.advance(nextSample);
    sampleAt(nextSample);
    nextSample += sampleStep;
  }
  if (target !== samples[samples.length - 1].t) run.advance(target);
  time = target;
  if (time >= config.horizonSeconds) {
    run.finish();
    phase = 'finished';
  }
}

function renderChart() {
  const canvas = byId('chart');
  const width = canvas.clientWidth, height = canvas.clientHeight;
  if (!width || !height) return;
  const dpr = window.devicePixelRatio || 1;
  const pixelsWide = Math.round(width * dpr), pixelsHigh = Math.round(height * dpr);
  if (canvas.width !== pixelsWide || canvas.height !== pixelsHigh) {
    canvas.width = pixelsWide;
    canvas.height = pixelsHigh;
  }
  const ctx = canvas.getContext('2d');
  if (!ctx) return;
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, width, height);
  const key = byId('metric').value;
  const end = config?.horizonSeconds || 1800;
  const frames = samples.slice();
  if (run && time > (frames.at(-1)?.t ?? 0)) {
    frames.push({ t: time, states: policies.map(p => run.getState(p.key)) });
  }
  let peak = key === 'active' ? 4 : 2;
  for (const frame of frames) for (const state of frame.states) peak = Math.max(peak, state[key]);
  const rough = peak / 4;
  const unit = 10 ** Math.floor(Math.log10(rough));
  const step = Math.max(1, ([1, 2, 5, 10].find(v => v * unit >= rough) || 10) * unit);
  const maxY = Math.ceil(peak / step) * step;
  const left = 30, right = width - 18, top = 10, bottom = height - 23;
  const x = t => left + (right - left) * t / end;
  const y = v => bottom - (bottom - top) * v / maxY;
  ctx.font = '11px "Segoe UI", Arial, sans-serif';
  ctx.fillStyle = '#536b66';
  ctx.textAlign = 'right';
  ctx.textBaseline = 'middle';
  ctx.lineWidth = 1;
  ctx.setLineDash([]);
  for (let tick = 0; tick <= maxY; tick += step) {
    ctx.fillText(String(tick), left - 6, y(tick));
    ctx.strokeStyle = '#dee7df';
    ctx.beginPath(); ctx.moveTo(left, y(tick)); ctx.lineTo(right, y(tick)); ctx.stroke();
  }
  ctx.textBaseline = 'top';
  for (let i = 0; i <= 4; i++) {
    ctx.textAlign = i === 0 ? 'left' : i === 4 ? 'right' : 'center';
    ctx.fillText(Math.round(end * i / 4) + (i === 4 ? ' с' : ''), x(end * i / 4), bottom + 6);
  }
  for (const [index, policy] of policies.entries()) {
    ctx.strokeStyle = ctx.fillStyle = policy.color;
    ctx.lineWidth = 2;
    ctx.setLineDash(policy.dash);
    ctx.beginPath();
    for (const [n, frame] of frames.entries()) {
      const cx = x(frame.t), cy = y(frame.states[index][key]);
      if (n === 0) ctx.moveTo(cx, cy);
      else {
        ctx.lineTo(cx, y(frames[n - 1].states[index][key]));
        ctx.lineTo(cx, cy);
      }
    }
    ctx.stroke();
    if (frames.length === 1) {
      ctx.beginPath(); ctx.arc(x(0), y(frames[0].states[index][key]), 2, 0, 2 * Math.PI); ctx.fill();
    }
  }
  canvas.setAttribute('aria-label', (key === 'active' ? 'Число работающих серверов' : 'Число запросов в очереди') + ' по четырём режимам за ' + Math.floor(time) + ' с');
}

function updateInputs() {
  const policy = byId('policy').value;
  const state = run.getState(policy);
  byId('mean').value = state.mean;
  byId('limit').value = state.limit;
  byId('limit').max = config.maxInstances;
  byId('mode-hint').textContent = ['BASELINE', 'THROTTLE'].includes(policy)
    ? 'Пул фиксирован. Лимит выше ' + config.initialInstances + ' не добавляет серверы.'
    : 'Контроллер может запустить дополнительные серверы в пределах лимита.';
  byId('feedback').textContent = '';
}

function render() {
  const statuses = { ready: 'Готов к запуску', running: 'Идёт расчёт', paused: 'На паузе', finished: 'Прогон завершён' };
  byId('run-status').textContent = statuses[phase];
  byId('clock').textContent = integer.format(Math.floor(time));
  byId('progress').value = time;
  byId('toggle').disabled = phase === 'finished';
  byId('toggle').textContent = phase === 'running' ? 'Пауза' : phase === 'paused' ? 'Продолжить' : 'Запустить';
  byId('finish').disabled = phase === 'finished';
  byId('reset').disabled = false;
  byId('settings-fields').disabled = false;
  for (const id of ['mean', 'limit', 'apply-settings']) byId(id).disabled = phase === 'finished';
  for (const { key } of policies) {
    const state = run.getState(key);
    metrics.forEach((field, index) => {
      const cell = rows.get(key)[index];
      const value = field === 'slo'
        ? (state.arrivals > 0 && Number.isFinite(state.slo) ? percentage.format(state.slo) : '·')
        : integer.format(state[field]);
      if (cell.textContent !== value) cell.textContent = value;
    });
  }
  renderChart();
}

function reset() {
  cancelAnimationFrame(animation);
  run = createRun(config, trace);
  phase = 'ready';
  time = 0;
  nextSample = sampleStep;
  samples = [];
  sampleAt(0);
  updateInputs();
  render();
}

function tick(stamp) {
  if (phase !== 'running') return;
  if (stamp - lastFrame >= 75) {
    const delta = (stamp - lastFrame) / 1000 * Number(byId('speed').value);
    lastFrame = stamp;
    advanceTo(Math.min(config.horizonSeconds, time + delta));
    render();
  }
  if (phase === 'running') animation = requestAnimationFrame(tick);
}

byId('toggle').addEventListener('click', () => {
  if (phase === 'running') {
    phase = 'paused';
    cancelAnimationFrame(animation);
  } else {
    phase = 'running';
    lastFrame = performance.now();
    animation = requestAnimationFrame(tick);
  }
  render();
});
byId('finish').addEventListener('click', () => {
  cancelAnimationFrame(animation);
  advanceTo(config.horizonSeconds);
  render();
});
byId('reset').addEventListener('click', reset);
byId('policy').addEventListener('change', updateInputs);
byId('metric').addEventListener('change', renderChart);
window.addEventListener('resize', renderChart);

byId('settings').addEventListener('submit', event => {
  event.preventDefault();
  const key = byId('policy').value;
  const mean = byId('mean').valueAsNumber;
  const limit = byId('limit').valueAsNumber;
  try {
    run.setSettings(key, mean, limit);
    const { name } = policies.find(p => p.key === key);
    byId('feedback').textContent = name + ', t = ' + number.format(time) + ' с. Среднее время ' + number.format(mean) + ' с, лимит ' + limit + '.';
    render();
  } catch {
    byId('feedback').textContent = 'Проверьте параметры и примените их до завершения прогона.';
  }
});

async function getFile(url) {
  const response = await fetch(url);
  if (!response.ok) throw new Error(String(response.status));
  return response;
}

async function loadExperiment() {
  try {
    const csv = await getFile('./web/service_time.csv');
    const [head, ...lines] = (await csv.text()).trim().split(/\r?\n/);
    const keys = head.trim().split(',');
    const groups = new Map();
    const counts = new Set();
    for (const line of lines) {
      const cells = line.split(',');
      const field = k => cells[keys.indexOf(k)];
      if (field('metric') !== 'success_rate') continue;
      const mean = Number(field('mean_service_seconds'));
      if (!groups.has(mean)) groups.set(mean, {});
      groups.get(mean)[field('policy')] = Number(field('mean')) * 100;
      counts.add(field('n'));
    }
    for (const [mean, values] of [...groups].sort((a, b) => a[0] - b[0])) {
      const row = byId('experiment-body').insertRow();
      const heading = document.createElement('th');
      heading.scope = 'row';
      heading.textContent = number.format(mean);
      row.append(heading);
      for (const policy of policies) row.insertCell().textContent = percentage.format(values[policy.key]) + ' %';
    }
    byId('experiment-note').textContent = counts.size === 1 ? 'Для каждой комбинации выполнено ' + [...counts][0] + ' прогонов. В таблице приведены средние значения.' : '';
  } catch {
    byId('experiment-note').textContent = 'Таблицу эксперимента загрузить не удалось. Она также приведена в отчёте.';
  }
}

loadExperiment();
try {
  config = await getFile('./web/config.json').then(r => r.json());
  trace = await loadTrace(config);
  byId('horizon').textContent = integer.format(config.horizonSeconds);
  byId('progress').max = config.horizonSeconds;
  reset();
} catch {
  byId('run-status').textContent = 'Ошибка загрузки';
  byId('error').hidden = false;
  byId('error').textContent = 'Не удалось загрузить модель. Обновите страницу и проверьте соединение.';
}
