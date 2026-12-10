'use strict';

const params = new URLSearchParams(location.search);
const kind = params.get('kind');
const id = params.get('id');
const title = document.querySelector('#stats-detail-title');
const scope = document.querySelector('#stats-detail-scope');
const status = document.querySelector('#stats-detail-status');
const retry = document.querySelector('#stats-detail-retry');
const content = document.querySelector('#stats-detail-content');
const detailTabs = document.querySelector('.stats-detail-tabs');
const scalingStatus = document.querySelector('#hero-scaling-status');
const scalingRetry = document.querySelector('#hero-scaling-retry');
const scalingResults = document.querySelector('#hero-scaling-results');
const back = document.querySelector('#stats-back');
const windowNames = { '24h': 'Last 24 hours', '7d': 'Last 7 days', '14d': 'Last 14 days',
  '30d': 'Last 30 days', patch: 'Current patch' };
const filters = new URLSearchParams(params);
filters.delete('kind');
filters.delete('id');
const spikeCategories = [['weapon', 'Weapon'], ['vitality', 'Vitality'], ['spirit', 'Spirit']];
let purchaseScan;
let heroManifestRequest;
let loadingDetails = false;
let detailsReady = false;
let loadingScaling = false;
const durationResults = new Map();
let scalingSelection = params.get('duration') ?? '30';
let stopScalingChart;
const listView = kind === 'item' ? 'item-stats' : 'hero-stats';
const facts = [windowNames[params.get('window') ?? '7d'], rankRangeLabel(params)];
filters.delete('tab');
filters.delete('duration');
const listingFilters = new URLSearchParams(filters);
if (kind === 'hero' && params.get('tab') === 'scaling') {
  listingFilters.set('tab', 'scaling');
  if (scalingBands.includes(params.get('duration'))) listingFilters.set('duration', params.get('duration'));
}
back.textContent = kind === 'item' ? 'All item stats' : 'All hero stats';
back.href = 'index.html' + (listingFilters.size ? '?' + listingFilters : '') + '#' + listView;
const navLink = document.querySelector(`[data-view="${listView}"]`);
navLink.href = back.href;
navLink.setAttribute('aria-current', 'location');

function reportCard(name, controls) {
  const panel = element('section', undefined, 'surface stats-report');
  const header = element('div', undefined, 'stats-report-head');
  header.append(element('h2', name));
  if (controls) header.append(controls);
  const results = element('div', undefined, 'stats-report-results');
  panel.append(header, results);
  return { panel, results };
}

function segmented(label, options, current, onChange) {
  const group = element('fieldset', undefined, 'stats-segments');
  group.append(element('legend', label, 'visually-hidden'));
  for (const [value, name] of options) {
    const option = element('label');
    const control = element('input', undefined, 'visually-hidden');
    control.type = 'radio';
    control.name = label;
    control.value = value;
    control.checked = value === current;
    control.addEventListener('change', () => onChange(value));
    option.append(control, element('span', name));
    group.append(option);
  }
  return group;
}

function reportTable(name, columns, rows, empty = 'No rows meet the match minimum.') {
  if (!rows.length) return element('p', empty, 'stats-empty muted');
  const table = dataTable(name, columns, rows);
  table.tabIndex = 0;
  table.setAttribute('role', 'region');
  table.setAttribute('aria-label', name);
  return table;
}

function showProfile(name, icon, category, facts) {
  title.replaceChildren(assetLabel(name, icon, kind, category));
  document.title = name + ' · EOMMStats';
  scope.replaceChildren(...facts.filter(Boolean).map(fact => element('span', fact)));
}

function itemEntry(item) {
  const cohort = new URLSearchParams(filters);
  if (kind === 'hero') cohort.set('hero', id);
  return statsEntry('item', item, cohort);
}

function purchaseCells(result) {
  return [displayRate(result.wins / result.matches), number.format(result.matches),
    purchaseTime(result.buyTime), result.netWorth == null ? '—' : roundedNumber(result.netWorth)];
}

function renderHero(detail) {
  const purchaseColumns = ['Item', 'Win rate', 'Matches', 'Avg. buy time', 'Avg. net worth'];
  const purchaseRows = buys => buys.map(row => [itemEntry(row.item), ...purchaseCells(row.result)]);

  const refreshLane = limit => lane.results.replaceChildren(reportTable('Lane items', purchaseColumns,
    purchaseRows(detail.lanes[limit]), 'No lane purchases meet the match minimum.'));
  const laneControls = element('div', undefined, 'stats-lane-controls');
  laneControls.append(element('span', 'Net worth at purchase', 'small muted'),
    segmented('Maximum lane net worth', Object.keys(detail.lanes).map(limit => [limit, '< ' + number.format(limit)]),
      '6000', refreshLane));
  const lane = reportCard('Lane items', laneControls);
  refreshLane('6000');

  const first = reportCard('First Tier 4 purchase',
    element('span', number.format(detail.firstMatches) + ' qualifying matches', 'small muted'));
  first.results.append(reportTable('First Tier 4 purchase', purchaseColumns, purchaseRows(detail.firstTierFour),
    'No first Tier 4 purchases meet the match minimum.'));

  let category = 'weapon';
  let mode = 'exact';
  const controls = segmented('Investment at first crossing', [['exact', 'Exactly 4,800'], ['crossing', '4,800+']],
    mode, value => { mode = value; refreshSpikes(); });
  const spikes = reportCard('4,800-soul investment', controls);
  const spikeControls = element('div', undefined, 'stats-spike-controls');
  const spikeCount = element('span', undefined, 'small muted');
  spikeControls.append(segmented('Item category', spikeCategories, category, value => {
    category = value;
    refreshSpikes();
  }), spikeCount);
  spikes.panel.insertBefore(spikeControls, spikes.results);
  function refreshSpikes() {
    const exact = mode === 'exact';
    const selected = exact ? detail.exactSpikes : detail.spikes;
    const matches = (exact ? detail.exactMatches : detail.spikeMatches)[category];
    spikeCount.textContent = number.format(matches) + ' qualifying matches';
    const rows = selected[category].map(row => {
      const build = element('div', undefined, 'stats-build');
      build.append(...row.items.map(itemEntry));
      return exact ? [build, ...purchaseCells(row.result)]
        : [build, number.format(row.investment), ...purchaseCells(row.result)];
    });
    const extraColumns = exact ? [] : ['Investment'];
    const label = spikeCategories.find(([value]) => value === category)[1];
    spikes.results.replaceChildren(reportTable(label + ' investment', ['Items held', ...extraColumns,
      ...purchaseColumns.slice(1)], rows, 'No item combinations meet the match minimum.'));
  }
  refreshSpikes();

  const notes = element('details', undefined, 'method stats-method');
  const coverage = detail.preparedDays === detail.days
    ? 'Loaded from the background refresh.' : 'Dates awaiting the background refresh were fetched on demand.';
  notes.append(element('summary', 'Coverage and ranking'),
    element('p', `Used ${number.format(detail.matchesScanned)} ranked matches for the selected dates and ranks. `
      + coverage + ' '
      + `Rows need at least ${detail.minimumMatches} matches and are ranked by the lower confidence bound of their win rate. `
      + 'Investment uses current shop prices and the items held at the first crossing.'));
  content.append(element('p', number.format(detail.appearances) + ' analyzed appearances', 'small muted purchase-coverage'),
    lane.panel, first.panel, spikes.panel, notes);
}

function renderItem(detail, facts) {
  const { item, overview } = detail;
  const category = item.category && item.category[0].toUpperCase() + item.category.slice(1);
  showProfile(item.name, item.icon, item.category, [category, 'Tier ' + number.format(item.tier),
    number.format(item.cost) + ' souls', ...facts, detail.selectedHero && detail.selectedHero + ' filter']);
  if (overview) {
    const metrics = element('dl', undefined, 'surface stats-kpis');
    for (const [label, value] of [
      ['Buyer matches', number.format(overview.matches)], ['Win rate', displayRate(overview.winRate)],
      ['Purchase rate', displayRate(overview.purchaseRate)],
      ['Avg. buy time', overview.buyTime == null ? '—' : purchaseTime(overview.buyTime)],
      ['Sell rate', displayRate(overview.sellRate)],
    ]) {
      const metric = element('div');
      metric.append(element('dt', label, 'small muted'), element('dd', value));
      metrics.append(metric);
    }
    content.append(metrics);
  }

  const sections = element('div', undefined, 'stats-item-grid');
  const buyers = reportCard('Top heroes by purchases', detail.selectedHero && element('span', 'All heroes', 'small muted'));
  buyers.results.append(reportTable('Top heroes by purchases', ['Hero', 'Win rate', 'Buyer matches'],
    detail.byHero.map(hero => [statsEntry('hero', hero, filters), displayRate(hero.winRate),
      number.format(hero.matches)]), 'No heroes have enough buyer matches.'));
  const timing = reportCard('Net worth at purchase');
  timing.results.append(reportTable('Net worth at purchase', ['Souls', 'Win rate', 'Buyer matches', 'Avg. buy time'],
    detail.netWorth.map(row => [`${number.format(row.from)}–${number.format(row.from + 4999)}`,
      displayRate(row.wins + row.losses ? row.wins / (row.wins + row.losses) : null),
      number.format(row.matches), purchaseTime(row.buyTime)]), 'No net worth ranges have enough buyer matches.'));
  sections.append(buyers.panel, timing.panel);
  content.append(sections);
}

function startPurchaseScan(detail) {
  const cutoff = Date.parse(detail.through) / 1000;
  const from = Date.parse(detail.from) / 1000;
  const days = [];
  const dayLength = 86400;
  for (let day = Math.floor(from / dayLength) * dayLength; day < cutoff && from < cutoff; day += dayLength) {
    days.push({ day, after: null, done: false, busy: false });
  }
  return {
    detail, cutoff, days, matchesScanned: 0, appearances: 0,
    first: new Map(), lanes: Object.fromEntries(detail.laneLimits.map(limit => [limit, new Map()])),
    spikes: Object.fromEntries(spikeCategories.map(([category]) => [category, new Map()])),
  };
}

function mergeRows(target, rows, keyOf) {
  for (const row of rows) {
    const key = keyOf(row);
    const saved = target.get(key);
    if (!saved) target.set(key, row);
    else row.totals.forEach((value, index) => { saved.totals[index] += value; });
  }
}

function mergePurchasePage(scan, page) {
  scan.matchesScanned += page.matchesScanned;
  scan.appearances += page.appearances;
  mergeRows(scan.first, page.firstTierFour, row => row.id);
  for (const [limit, rows] of Object.entries(page.lanes)) {
    mergeRows(scan.lanes[limit], rows, row => row.id);
  }
  for (const [category, rows] of Object.entries(page.spikes)) {
    mergeRows(scan.spikes[category], rows, row => row.ids.join(','));
  }
}

function purchaseScore([matches, wins]) {
  const rate = wins / matches;
  const z = 1.96;
  const variance = (rate * (1 - rate) + z * z / (4 * matches)) / matches;
  return (rate + z * z / (2 * matches) - z * Math.sqrt(variance)) / (1 + z * z / matches);
}

function finishPurchaseScan(scan) {
  const { shop, minimumMatches } = scan.detail;
  const result = ([matches, wins, time, netWorth, knownWorth]) => ({
    matches, wins, buyTime: time / matches, netWorth: knownWorth ? netWorth / knownWorth : null,
  });
  const sum = rows => rows.reduce((count, row) => count + row.totals[0], 0);
  const top = rows => rows.filter(row => row.totals[0] >= minimumMatches)
    .sort((a, b) => purchaseScore(b.totals) - purchaseScore(a.totals) || b.totals[0] - a.totals[0]
      || String(a.ids ?? a.id).localeCompare(String(b.ids ?? b.id)))
    .slice(0, 8);
  const buys = rows => top([...rows]).map(row => ({ item: shop[row.id], result: result(row.totals) }));
  const spikes = rows => top(rows).map(row => ({
    items: row.ids.map(id => shop[id]), investment: row.investment, result: result(row.totals),
  }));

  const report = {
    ...scan.detail, shop: undefined, matchesScanned: scan.matchesScanned, appearances: scan.appearances,
    preparedDays: scan.days.filter(day => day.prepared).length, days: scan.days.length,
    firstMatches: sum([...scan.first.values()]), firstTierFour: buys(scan.first.values()),
    lanes: Object.fromEntries(Object.entries(scan.lanes).map(([limit, rows]) => [limit, buys(rows.values())])),
    spikes: {}, exactSpikes: {}, spikeMatches: {}, exactMatches: {},
  };
  for (const [category] of spikeCategories) {
    const rows = [...scan.spikes[category].values()];
    const exact = rows.filter(row => row.investment === 4800);
    report.spikeMatches[category] = sum(rows);
    report.exactMatches[category] = sum(exact);
    report.spikes[category] = spikes(rows);
    report.exactSpikes[category] = spikes(exact);
  }
  return report;
}

async function fetchStats(url) {
  const response = await fetch(url);
  if (response.ok) return response.json();
  const payload = await response.json().catch(() => ({}));
  const error = new Error(payload.error || 'Stats are temporarily unavailable.');
  error.retryable = response.status === 429 || response.status >= 500;
  throw error;
}

async function fetchStatsWithRetry(url) {
  try {
    return await fetchStats(url);
  } catch (error) {
    if (!error.retryable && !(error instanceof TypeError)) throw error;
    await new Promise(resolve => setTimeout(resolve, 1500));
    return fetchStats(url);
  }
}

async function scanPurchasePages(scan) {
  let failure;
  const update = () => {
    const complete = scan.days.filter(day => day.done).length;
    const nowScanned = number.format(scan.matchesScanned);
    message(status, `Loading purchase stats · ${complete} of ${scan.days.length} dates complete · ${nowScanned} matches`);
  };
  update();

  async function nextDay() {
    while (!failure) {
      const day = scan.days.find(day => !day.done && !day.busy);
      if (!day) return;
      day.busy = true;
      try {
        while (!day.done && !failure) {
          const query = new URLSearchParams(filters);
          query.set('id', id);
          query.set('cutoff', scan.cutoff);
          query.set('day', day.day);
          query.set('shopVersion', scan.detail.shopVersion);
          if (day.after != null) query.set('after', day.after);
          const page = await fetchStatsWithRetry('hero-purchases.json?' + query);
          mergePurchasePage(scan, page);
          day.after = page.next;
          day.done = page.next == null;
          day.prepared = page.prepared === true;
          update();
        }
      } catch (error) {
        failure ??= error;
      } finally {
        day.busy = false;
      }
    }
  }

  await Promise.all(Array.from({ length: 3 }, nextDay));
  if (failure) throw failure;
  return finishPurchaseScan(scan);
}

function heroManifest() {
  if (!heroManifestRequest) {
    heroManifestRequest = fetchStatsWithRetry('stats-detail.json?' + params).then(detail => {
      const through = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' })
        .format(new Date(detail.through));
      showProfile(detail.name, detail.icon, null, [...facts, detail.patch, 'Data through ' + through]);
      return detail;
    }).catch(error => {
      heroManifestRequest = null;
      throw error;
    });
  }
  return heroManifestRequest;
}

async function heroReport() {
  if (!purchaseScan) {
    purchaseScan = startPurchaseScan(await heroManifest());
  }
  const { detail } = purchaseScan;
  const key = 'hero-purchases-v2:' + params;
  try {
    const stored = JSON.parse(sessionStorage.getItem(key));
    if (stored?.through === detail.through && stored.from === detail.from && stored.shopVersion === detail.shopVersion) {
      return stored;
    }
  } catch {
    // Stats still work when storage is unavailable.
  }
  const report = await scanPurchasePages(purchaseScan);
  try {
    sessionStorage.setItem(key, JSON.stringify(report));
  } catch {
    // The calculated stats can still be displayed.
  }
  return report;
}

function renderScalingChart(points) {
  const chart = element('figure', undefined, 'scaling-chart');
  const readout = element('figcaption', undefined, 'scaling-readout');
  const plot = element('div', undefined, 'scaling-plot');
  plot.setAttribute('role', 'group');
  plot.setAttribute('aria-label', 'Win rate chart by match length');
  const canvas = element('canvas');
  canvas.setAttribute('aria-hidden', 'true');
  plot.append(canvas);
  chart.append(readout, plot, element('p', 'Match length (minutes)', 'scaling-axis-title small muted'));

  const available = points.filter(point => point.stats?.winRate != null);
  if (!available.length) return element('p', 'No scored matches to plot.', 'stats-empty muted');
  const ctx = canvas.getContext('2d');
  if (!ctx) return element('p', 'Chart unavailable. Match counts and win rates are below.', 'stats-empty muted');
  const rates = available.map(point => point.stats.winRate);
  const low = Math.min(0.4, ...rates);
  const high = Math.max(0.6, ...rates);
  const step = high - low > 0.35 ? 0.1 : 0.05;
  const firstTick = Math.floor(low / step + 1e-8);
  const lastTick = Math.ceil(high / step - 1e-8);
  const minimum = firstTick * step;
  const maximum = lastTick * step;
  function draw() {
    const { width, height } = plot.getBoundingClientRect();
    if (!width || !height || !chart.isConnected) return;
    const dpr = window.devicePixelRatio || 1;
    canvas.width = Math.round(width * dpr);
    canvas.height = Math.round(height * dpr);
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    const style = getComputedStyle(plot);
    const left = 42;
    const right = width - 22;
    const top = 14;
    const bottom = height - 29;
    const x = index => left + (right - left) * index / (points.length - 1);
    const y = rate => bottom - (bottom - top) * (rate - minimum) / (maximum - minimum);
    const accent = style.getPropertyValue('--accent').trim();
    ctx.font = `13px ${style.fontFamily}`;
    ctx.fillStyle = style.color;
    ctx.textAlign = 'right';
    ctx.textBaseline = 'middle';
    for (let tick = firstTick; tick <= lastTick; tick++) {
      const rate = tick * step;
      const line = y(rate);
      const midpoint = Math.round(rate * 100) === 50;
      ctx.strokeStyle = style.getPropertyValue(midpoint ? '--comparison' : '--border').trim();
      ctx.setLineDash(midpoint ? [4, 4] : []);
      ctx.beginPath();
      ctx.moveTo(left, line);
      ctx.lineTo(right, line);
      ctx.stroke();
      ctx.fillText(`${Math.round(rate * 100)}%`, left - 8, line);
    }
    ctx.setLineDash([]);
    ctx.textAlign = 'center';
    const labelInterval = width < 440 ? 3 : width < 780 ? 2 : 1;
    for (let i = 0; i < points.length; i += labelInterval) {
      ctx.fillText(durationLabel(points[i].band).replace(' min', ''), x(i), bottom + 17);
    }
    ctx.strokeStyle = accent;
    ctx.lineWidth = 2;
    let connected = false;
    ctx.beginPath();
    for (const [index, point] of points.entries()) {
      if (!point.control) {
        connected = false;
        continue;
      }
      const position = [x(index), y(point.stats.winRate)];
      if (connected) ctx.lineTo(...position);
      else ctx.moveTo(...position);
      connected = true;
      point.control.style.left = position[0] + 'px';
      point.control.style.top = position[1] + 'px';
    }
    ctx.stroke();
  }

  function select(point) {
    scalingSelection = point.band;
    for (const other of available) {
      const selected = other === point;
      other.control.setAttribute('aria-pressed', String(selected));
      other.control.tabIndex = selected ? 0 : -1;
    }
    readout.replaceChildren(
      element('strong', durationLabel(point.band)),
      element('span', `${displayRate(point.stats.winRate)} win rate`, 'scaling-readout-rate'),
      element('span', `${number.format(point.stats.matches)} scored matches`, 'muted'),
    );
  }

  for (const [index, point] of available.entries()) {
    const control = element('button', undefined, 'scaling-point');
    point.control = control;
    control.type = 'button';
    control.setAttribute('aria-label', `${durationLabel(point.band)}, ${displayRate(point.stats.winRate)} win rate, ${number.format(point.stats.matches)} scored matches`);
    control.addEventListener('pointerenter', () => select(point));
    control.addEventListener('focus', () => select(point));
    control.addEventListener('click', () => select(point));
    control.addEventListener('keydown', event => {
      const indices = { ArrowLeft: index - 1, ArrowRight: index + 1, Home: 0, End: available.length - 1 };
      if (!(event.key in indices)) return;
      event.preventDefault();
      available[indices[event.key]]?.control.focus();
    });
    plot.append(control);
  }
  select(available.find(point => point.band === scalingSelection) ?? available[0]);
  const observer = new ResizeObserver(draw);
  observer.observe(plot);
  document.fonts.ready.then(draw);
  stopScalingChart = () => observer.disconnect();
  return chart;
}

function renderScaling() {
  stopScalingChart?.();
  const wasOpen = scalingResults.querySelector('.scaling-data')?.open;
  const points = scalingBands.map(band => ({ band, stats: durationResults.get(band) }));
  const rows = points.map(({ band, stats }) => [
    durationLabel(band),
    stats === undefined ? 'Unavailable' : displayRate(stats?.winRate),
    stats === undefined ? '—' : number.format(stats?.matches ?? 0),
  ]);
  const table = reportTable('Win rate by match length', ['Match length', 'Win rate', 'Scored matches'], rows);
  const details = element('details', undefined, 'scaling-data');
  details.open = Boolean(wasOpen);
  details.append(element('summary', 'View match counts and win rates'), table);
  scalingResults.replaceChildren(renderScalingChart(points), details);
}

async function loadScaling() {
  if (loadingScaling || durationResults.size === scalingBands.length) return;
  loadingScaling = true;
  scalingRetry.hidden = true;
  message(scalingStatus, 'Loading win rates by match length…');
  try {
    const detail = await heroManifest();
    const query = new URLSearchParams(filters);
    query.set('hero', id);
    query.set('cutoff', Date.parse(detail.through) / 1000);
    const pending = [scalingSelection, ...scalingBands.filter(band => band !== scalingSelection)]
      .filter(band => scalingBands.includes(band) && !durationResults.has(band));
    async function nextDuration() {
      while (pending.length) {
        const band = pending.shift();
        const bandQuery = new URLSearchParams(query);
        bandQuery.set('duration', band);
        try {
          const report = await fetchStatsWithRetry('hero-scaling.json?' + bandQuery);
          durationResults.set(band, report.rows[0] ?? null);
        } catch {
          // Keep successful bands available and retry missing results on demand.
        }
      }
    }
    await Promise.all(Array.from({ length: 2 }, nextDuration));
    renderScaling();
    const incomplete = durationResults.size < scalingBands.length;
    message(scalingStatus, incomplete ? 'Some match lengths are temporarily unavailable.' : '');
    scalingRetry.hidden = !incomplete;
  } catch (error) {
    message(scalingStatus, error instanceof SyntaxError ? 'Scaling stats are temporarily unavailable.' : error.message);
    scalingRetry.hidden = false;
  } finally {
    loadingScaling = false;
  }
}

async function load() {
  const validKind = kind === 'hero' || kind === 'item';
  if (!validKind || !/^[1-9][0-9]{0,9}$/.test(id ?? '')) {
    message(status, 'Choose a hero or item from the stats list.');
    return;
  }
  if (loadingDetails || detailsReady) return;
  loadingDetails = true;

  message(status, kind === 'hero' ? 'Analyzing ranked purchases…' : 'Loading item stats…');
  retry.hidden = true;
  content.replaceChildren();
  try {
    if (kind === 'hero') renderHero(await heroReport());
    else renderItem(await fetchStats('stats-detail.json?' + params), facts);
    detailsReady = true;
    message(status, '');
  } catch (error) {
    const reason = error instanceof SyntaxError ? 'Stats are temporarily unavailable.' : error.message;
    const progress = purchaseScan ? ` Analysis paused at ${number.format(purchaseScan.matchesScanned)} matches.` : '';
    message(status, reason + progress);
    retry.textContent = purchaseScan ? 'Resume analysis' : 'Retry';
    retry.hidden = false;
  } finally {
    loadingDetails = false;
  }
}

retry.addEventListener('click', load);
if (kind === 'hero' && /^[1-9][0-9]{0,2}$/.test(id ?? '')) {
  const tabs = [...detailTabs.querySelectorAll('[role="tab"]')];
  const [purchasesTab, scalingTab] = tabs;
  const purchasePanel = document.getElementById(purchasesTab.getAttribute('aria-controls'));
  purchasePanel.setAttribute('role', 'tabpanel');
  purchasePanel.setAttribute('aria-labelledby', purchasesTab.id);
  detailTabs.hidden = false;
  function selectDetailTab(tab) {
    showStatsTab(tabs, tab);
    if (tab === scalingTab) loadScaling();
    else load();
  }
  bindStatsTabs(tabs, selectDetailTab);
  scalingRetry.addEventListener('click', loadScaling);
  selectDetailTab(params.get('tab') === 'scaling' ? scalingTab : purchasesTab);
} else {
  load();
}
