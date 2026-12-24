// The layout editor: drag to move, pull the corner to resize, or use the arrow keys.
import { el, field, newId } from '/lib.js';

const GRID = 24;
const clamp = (v, low, high) => Math.min(high, Math.max(low, v));

const size = { key: 'size', label: 'Text size', type: 'select', number: true, options: [[1, 'Normal'], [0.8, 'Small'], [1.25, 'Large'], [1.6, 'Extra large'], [2.2, 'Huge']] };
const fit = (first) => ({ key: 'fit', label: 'Picture size', type: 'select', options: first === 'fit' ? [['fit', 'Show the whole picture'], ['fill', 'Fill the tile, cutting the edges']] : [['fill', 'Fill the tile, cutting the edges'], ['fit', 'Show the whole picture']] });
const some = (kind, label) => ({ key: 'ids', label, type: 'checks', from: kind, help: 'Leave all unticked to show everything.' });
const one = (kind, label) => ({ key: 'id', label, type: 'select', from: kind });

export const TILES = {
  clock: ['Clock', 7, 5, [{ key: 'flip', label: 'Flip clock', type: 'checkbox' }, { key: 'seconds', label: 'Show seconds', type: 'checkbox' }, { key: 'hideDate', label: 'Hide the date', type: 'checkbox' }, { key: 'timezone', label: 'Other time zone', list: 'zones', help: 'For a second clock, such as Europe/Paris.' }, { key: 'label', label: 'Label' }]],
  weather: ['Weather', 7, 7, [{ key: 'hideDays', label: 'Hide the coming days', type: 'checkbox' }]],
  month: ['Month calendar', 11, 15, [{ key: 'weeks', label: 'Weeks', type: 'number', min: 1, max: 8, placeholder: '5' }, some('calendars', 'Calendars')]],
  agenda: ['Coming up', 7, 10, [{ key: 'days', label: 'Days ahead', type: 'number', min: 1, max: 60, placeholder: '14' }, some('calendars', 'Calendars')]],
  camera: ['Camera', 7, 7, [{ key: 'ids', label: 'Cameras', type: 'checks', from: 'cameras', help: 'Tick more than one to take turns.' }, { key: 'every', label: 'Seconds for each camera', type: 'number', min: 3, placeholder: '10' }, fit('fit'), { key: 'live', label: 'Live video instead of pictures', type: 'checkbox', help: 'Small TV sticks can play only one or two at a time.' }, { key: 'hideName', label: 'Hide the name', type: 'checkbox' }]],
  entities: ['Home Assistant', 6, 7, [{ key: 'title', label: 'Title', placeholder: 'Home' }, some('entities', 'Entities')]],
  devices: ['Devices', 6, 6, [some('devices', 'Devices')]],
  news: ['News', 10, 6, [some('feeds', 'Sources')]],
  photos: ['Photos', 10, 10, [{ key: 'ids', label: 'Immich albums', type: 'checks', from: 'albums', empty: 'Add albums under Photos and logo.', help: 'Leave all unticked to show every album, and the photos stored on the board.' }, { key: 'every', label: 'Seconds for each photo', type: 'number', min: 5, placeholder: '60' }, { key: 'inOrder', label: 'Show in album order, not shuffled', type: 'checkbox' }, fit('fill')]],
  countdown: ['Countdown', 6, 5, [some('countdowns', 'Countdowns')]],
  message: ['Message', 8, 4, [{ key: 'text', label: 'Text', type: 'textarea', help: 'Leave empty to take turns through all your messages.' }]],
  quote: ['Quote of the day', 8, 4, []],
  metric: ['Number', 5, 5, [one('metrics', 'Number')]],
  graph: ['Graph', 10, 9, [one('metrics', 'Number')]],
  gauge: ['Gauge', 6, 6, [one('metrics', 'Number')]],
  logo: ['Logo', 6, 4, []],
};
const NO_SIZE = ['photos', 'camera', 'logo'];

const named = (config, kind) => config[kind].map((x) => [x.id, x.name || x.entity || x.host || 'Unnamed']);

function describe(tile, config) {
  const pages = [tile, ...tile.also];
  if (pages.length > 1) return `then ${tile.also.map((p) => TILES[p.type][0]).join(', ')}`;
  const o = tile.opts;
  const kind = { camera: 'cameras', metric: 'metrics', graph: 'metrics', gauge: 'metrics' }[tile.type];
  if (!kind) return '';
  const names = named(config, kind);
  const ids = o.ids?.length ? o.ids : o.id ? [o.id] : [names[o.slot ?? 0]?.[0]];
  return ids.map((id) => names.find((n) => n[0] === id)?.[1]).filter(Boolean).join(', ') || 'Not chosen yet';
}

/** The layouts in the order the remote goes through them. Each has a name and tiles. */
export const layoutsOf = (screen) => [screen, ...screen.more];

/** Edits the tiles of one layout, which is either the screen itself or one of its `more`. */
export function layoutEditor(config, layout, presets, changed) {
  const root = el('div');
  let selected = null;
  let mode = 'tiles';
  const screen = config.screen;

  function options(page, kind) {
    const defs = [...TILES[page.type][3]];
    if (!NO_SIZE.includes(page.type)) defs.push(size);
    if (!['photos', 'camera'].includes(page.type) && kind === 'main') defs.push({ key: 'clear', label: 'No background, for use over a photo', type: 'checkbox' });
    return defs.map((def) => {
      const d = { ...def };
      if (d.from) d.options = d.type === 'select' ? [['', 'First one'], ...named(config, d.from)] : named(config, d.from);
      if (d.type === 'number') d.empty = undefined;
      // A tile from a starting layout points at "the second camera". Show which one that is.
      if (d.key === 'id' && !page.opts.id && page.opts.slot) d.options[0][1] = d.options[1 + page.opts.slot]?.[1] ?? 'Not chosen yet';
      return field(page.opts, d.key, d, () => {
        if (page.opts[d.key] === undefined || page.opts[d.key] === '') delete page.opts[d.key];
        changed();
        drawStage();
      });
    });
  }

  const stage = el('div', { class: `stage ${screen.orientation}` });
  stage.style.aspectRatio = screen.orientation === 'portrait' ? '9 / 16' : '16 / 9';
  const side = el('div', { class: 'side' });

  function place(node, t) {
    node.style.left = `${(t.x / GRID) * 100}%`;
    node.style.top = `${(t.y / GRID) * 100}%`;
    node.style.width = `${(t.w / GRID) * 100}%`;
    node.style.height = `${(t.h / GRID) * 100}%`;
  }

  /** Dragging and arrow keys work the same for tiles and for the alert area. */
  function movable(node, t) {
    const drag = (e, resize) => {
      e.preventDefault();
      const box = stage.getBoundingClientRect();
      const from = { x: e.clientX, y: e.clientY, ...{ tx: t.x, ty: t.y, tw: t.w, th: t.h } };
      node.setPointerCapture(e.pointerId);
      const move = (ev) => {
        const dx = Math.round(((ev.clientX - from.x) / box.width) * GRID);
        const dy = Math.round(((ev.clientY - from.y) / box.height) * GRID);
        const before = `${t.x},${t.y},${t.w},${t.h}`;
        if (resize) { t.w = clamp(from.tw + dx, 2, GRID - t.x); t.h = clamp(from.th + dy, 2, GRID - t.y); }
        else { t.x = clamp(from.tx + dx, 0, GRID - t.w); t.y = clamp(from.ty + dy, 0, GRID - t.h); }
        if (before !== `${t.x},${t.y},${t.w},${t.h}`) { place(node, t); changed(); }
      };
      const stop = () => { node.removeEventListener('pointermove', move); node.removeEventListener('pointerup', stop); node.removeEventListener('pointercancel', stop); };
      node.addEventListener('pointermove', move);
      node.addEventListener('pointerup', stop);
      node.addEventListener('pointercancel', stop);
    };
    node.addEventListener('pointerdown', (e) => {
      if (e.button) return;
      if (mode === 'tiles' && selected !== t) { selected = t; drawStage(); drawSide(); const again = stage.querySelector('.selected'); again?.focus(); return; }
      drag(e, e.target.classList.contains('handle'));
    });
    node.addEventListener('keydown', (e) => {
      const step = { ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1] }[e.key];
      if (step) {
        e.preventDefault();
        if (e.shiftKey) { t.w = clamp(t.w + step[0], 2, GRID - t.x); t.h = clamp(t.h + step[1], 2, GRID - t.y); }
        else { t.x = clamp(t.x + step[0], 0, GRID - t.w); t.y = clamp(t.y + step[1], 0, GRID - t.h); }
        place(node, t);
        changed();
      } else if ((e.key === 'Delete' || e.key === 'Backspace') && mode === 'tiles') remove(t);
      else if (e.key === 'Enter' && mode === 'tiles') { selected = t; drawStage(); drawSide(); }
    });
  }

  function remove(t) {
    layout.tiles = layout.tiles.filter((x) => x !== t);
    selected = null;
    changed();
    drawStage();
    drawSide();
  }

  function drawStage() {
    if (mode === 'alert') {
      const node = el('div', { class: 'tile alert selected', tabindex: 0, 'aria-label': 'Alert area. Arrow keys move it, Shift and arrow keys resize it.' }, el('span', {}, 'Camera alerts open here'), el('i', { class: 'handle' }));
      place(node, screen.alertArea);
      movable(node, screen.alertArea);
      stage.replaceChildren(node);
      return;
    }
    stage.replaceChildren(...layout.tiles.map((t) => {
      const name = TILES[t.type][0];
      const node = el('div', {
        class: `tile${t === selected ? ' selected' : ''}${t.type === 'photos' ? ' photo' : ''}`, tabindex: 0, 'data-type': t.type,
        'aria-label': `${name}. Arrow keys move it, Shift and arrow keys resize it, Delete removes it.`,
      }, el('span', {}, name, el('small', {}, describe(t, config))), t === selected && el('i', { class: 'handle' }));
      place(node, t);
      movable(node, t);
      return node;
    }));
  }

  function drawSide() {
    if (mode === 'alert') {
      side.replaceChildren(
        el('h2', {}, 'Alert area'),
        el('p', { class: 'help' }, 'Drag the box to choose where live video opens when a camera sees something. Your tiles stay as they are underneath.'),
        el('button', { onclick: () => { Object.assign(screen.alertArea, { x: 0, y: 0, w: GRID, h: GRID }); changed(); drawStage(); } }, 'Use the whole screen'),
      );
      return;
    }
    const t = selected;
    if (!t) { side.replaceChildren(el('h2', {}, 'No tile selected'), el('p', { class: 'help' }, 'Select a tile to change it. Then drag it to move it, or pull its corner to resize it.')); return; }
    const order = (to) => { layout.tiles = to === 'front' ? [...layout.tiles.filter((x) => x !== t), t] : [t, ...layout.tiles.filter((x) => x !== t)]; changed(); drawStage(); };
    const more = el('select', { 'aria-label': 'Add content that takes turns here', onchange: () => {
      t.also.push({ type: more.value, opts: {} });
      changed(); drawStage(); drawSide();
    } }, el('option', { value: '' }, 'Add something to take turns…'), Object.entries(TILES).map(([k, v]) => el('option', { value: k }, v[0])));
    side.replaceChildren(
      el('h2', {}, TILES[t.type][0]),
      ...options(t, 'main'),
      ...t.also.map((p, i) => el('div', { class: 'page' }, el('div', { class: 'row' }, el('h2', {}, `Then: ${TILES[p.type][0]}`), el('button', { class: 'link', onclick: () => { t.also.splice(i, 1); changed(); drawStage(); drawSide(); } }, 'Remove')), ...options(p))),
      el('div', { class: 'page' }, el('div', { class: 'field' }, more), t.also.length > 0 && field(t, 'every', { label: 'Seconds for each', type: 'number', min: 3, empty: 20 }, changed)),
      el('div', { class: 'row' }, el('button', { onclick: () => order('front') }, 'Bring to front'), el('button', { onclick: () => order('back') }, 'Send to back'), el('button', { class: 'danger', onclick: () => remove(t) }, 'Remove tile')),
    );
  }

  const add = el('select', { 'aria-label': 'Add a tile', onchange: () => {
    const [, w, h] = TILES[add.value];
    selected = { id: newId(), type: add.value, x: Math.floor((GRID - w) / 2), y: Math.floor((GRID - h) / 2), w, h, opts: {}, also: [], every: 20 };
    layout.tiles.push(selected);
    add.value = '';
    changed(); drawStage(); drawSide();
  } }, el('option', { value: '' }, 'Add a tile…'), Object.entries(TILES).map(([k, v]) => el('option', { value: k }, v[0])));

  const preset = el('select', { 'aria-label': 'Fill with a ready-made layout', onchange: () => {
    layout.tiles = presets[preset.value][screen.orientation].map((t) => ({ opts: {}, also: [], every: 20, ...structuredClone(t), id: newId() }));
    selected = null;
    preset.value = '';
    changed(); drawStage(); drawSide();
  } }, el('option', { value: '' }, 'Fill with a ready-made layout…'), Object.entries(presets).map(([k, v]) => el('option', { value: k }, v.label)));

  const toggle = el('button', { 'aria-pressed': 'false', onclick: () => {
    mode = mode === 'tiles' ? 'alert' : 'tiles';
    toggle.textContent = mode === 'tiles' ? 'Edit alert area' : 'Back to tiles';
    toggle.setAttribute('aria-pressed', String(mode === 'alert'));
    add.disabled = preset.disabled = mode === 'alert';
    drawStage(); drawSide();
  } }, 'Edit alert area');
  for (const s of [add, preset]) s.style.width = 'auto';

  root.append(el('div', { class: 'row' }, add, preset, toggle), el('div', { class: 'editor' }, stage, side));
  drawStage();
  drawSide();
  return root;
}
