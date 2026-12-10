'use strict';

const percent = new Intl.NumberFormat(undefined, { style: 'percent', maximumFractionDigits: 1 });
const number = new Intl.NumberFormat();
const lobbyRanks = ['Initiate', 'Seeker', 'Acolyte', 'Sentinel', 'Mystic', 'Ritualist',
  'Emissary', 'Oracle', 'Phantom', 'Ascendant', 'Eternus'];
const assetSource = 'https://assets-bucket.deadlock-api.com/assets-api-res/';
const scalingBands = Array.from({ length: 13 }, (_, index) => String(index * 5));

function durationLabel(band) {
  return band === '60' ? '60+ min' : `${band}–${Number(band) + 5} min`;
}

function showStatsTab(tabs, selected) {
  for (const button of tabs) {
    const active = button === selected;
    button.setAttribute('aria-selected', String(active));
    button.tabIndex = active ? 0 : -1;
    document.getElementById(button.getAttribute('aria-controls')).hidden = !active;
  }
}

function bindStatsTabs(tabs, select) {
  tabs.forEach((tab, index) => {
    tab.addEventListener('click', () => select(tab));
    tab.addEventListener('keydown', event => {
      const destinations = {
        ArrowLeft: (index - 1 + tabs.length) % tabs.length,
        ArrowRight: (index + 1) % tabs.length,
        Home: 0,
        End: tabs.length - 1,
      };
      const target = tabs[destinations[event.key]];
      if (!target) return;
      event.preventDefault();
      select(target);
      target.focus();
    });
  });
}


function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text !== undefined) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function assetImage(url, type) {
  if (typeof url !== 'string' || !url.startsWith(assetSource)) return null;
  const image = element('img', undefined, `asset-image asset-${type}`);
  image.alt = '';
  image.width = 32;
  image.height = 32;
  image.loading = 'lazy';
  image.decoding = 'async';
  image.referrerPolicy = 'no-referrer';
  image.addEventListener('error', () => image.classList.add('asset-missing'), { once: true });
  image.src = url;
  return image;
}

function assetLabel(label, url, type, category) {
  const image = assetImage(url, type === 'item' ? 'item-art' : type);
  if (!image && !category) return label;
  const content = element('span', undefined, 'asset-label');
  if (type === 'item') {
    const frame = element('span', undefined, 'asset-item');
    if (image) frame.append(image);
    content.append(frame, element('span', label));
    if (category) {
      const categoryName = category.charAt(0).toUpperCase() + category.slice(1);
      content.dataset.category = category;
      frame.title = categoryName;
      content.append(element('span', ', ' + categoryName, 'visually-hidden'));
    }
  } else {
    content.append(image, element('span', label));
  }
  return content;
}

function rankIcon(tier) {
  return assetSource + 'images/ranks/rank' + String(tier).padStart(2, '0') + '_lg.webp';
}

function message(node, text) {
  node.textContent = text;
  node.hidden = !text;
}

function displayRate(value) {
  return value == null ? '—' : percent.format(value);
}

function dataTable(title, columns, rows) {
  const table = element('table', undefined, 'data-table');
  table.setAttribute('aria-label', title);
  const header = element('thead');
  const headerRow = element('tr');
  for (const column of columns) {
    const cell = element('th', column);
    cell.scope = 'col';
    headerRow.append(cell);
  }
  header.append(headerRow);
  const body = element('tbody');
  for (const [label, ...values] of rows) {
    const row = element('tr');
    const labelCell = element('th');
    if (label instanceof Node) labelCell.append(label);
    else labelCell.textContent = label;
    labelCell.scope = 'row';
    row.append(labelCell);
    for (const value of values) {
      const cell = element('td');
      if (value instanceof Node) cell.append(value);
      else cell.textContent = value;
      row.append(cell);
    }
    body.append(row);
  }
  table.append(header, body);
  const wrap = element('div', undefined, 'table-wrap');
  wrap.append(table);
  return wrap;
}

function purchaseTime(seconds) {
  const rounded = Math.round(seconds);
  return Math.floor(rounded / 60) + ':' + String(rounded % 60).padStart(2, '0');
}

const roundedNumber = value => number.format(Math.round(value));

function rankRangeLabel(params) {
  const low = lobbyRanks[params.get('minRank') - 1];
  const high = lobbyRanks[params.get('maxRank') - 1];
  if (low === high) return low ?? 'All ranks';
  if (low && high) return low + '–' + high;
  return low ? low + ' and above' : 'Up to ' + high;
}

function statsEntry(kind, row, filters) {
  const art = assetLabel(row.name, row.icon, kind, row.category);
  if (row.id == null) return art;
  const params = new URLSearchParams(filters);
  if (kind === 'hero') params.delete('hero');
  params.set('kind', kind);
  params.set('id', row.id);
  const link = element('a', undefined, 'stats-entry');
  link.href = 'stats.html?' + params;
  link.append(art);
  return link;
}
