import { api, el, field, newId } from '/lib.js';
import { layoutEditor, layoutsOf } from '/editor.js';

const $ = (s) => document.querySelector(s);
let saved;
let config;
let presets;
let status = { problems: {}, homeassistant: {}, controllable: [] };
let entities = [];
let current;

/** What the board sends in place of a stored password. */
const MASK = '••••••••';

const dirty = () => JSON.stringify(config) !== JSON.stringify(saved);
const showSave = () => { $('#savebar').hidden = !dirty(); };
const changed = () => showSave();

function say(node, message, ok) {
  node.className = `result ${ok ? 'ok' : 'bad'}`;
  node.textContent = message;
}

// --- Lists of things, such as calendars and cameras ------------------------------------

const origin = { key: 'source', label: 'Comes from', type: 'select', options: [['direct', 'An ICS link or file'], ['homeassistant', 'Home Assistant']], redraw: true };
const COLOURS = ['#5b8def', '#2fa37c', '#c97a2b', '#a873dd', '#d4587a', '#4fa3b8'];
const SIGHTINGS = [['person', 'Person'], ['vehicle', 'Vehicle'], ['animal', 'Animal'], ['package', 'Package'], ['doorbell', 'Doorbell'], ['motion', 'Any motion']];

const LISTS = {
  calendars: {
    one: 'calendar', test: 'Test', job: 'calendar',
    fresh: () => ({ name: '', source: 'direct', url: '', entity: '', color: COLOURS[config.calendars.length % COLOURS.length], weekdaysOnly: false, refresh: 15 }),
    about: (c) => (c.source === 'homeassistant' ? c.entity : c.url.startsWith('file:') ? c.url.slice(5) : c.url && 'ICS link'),
    fields: (c) => [
      { key: 'name', label: 'Name' }, { key: 'color', label: 'Colour', type: 'color' }, origin,
      c.source === 'homeassistant'
        ? { key: 'entity', label: 'Calendar entity', list: 'entities', placeholder: 'calendar.family' }
        : { key: 'url', label: 'ICS address', wide: true, placeholder: 'https://calendar.google.com/calendar/ical/…/basic.ics', help: 'In Google Calendar: Settings, your calendar, “Secret address in iCal format”. The board only reads it.' },
      { key: 'refresh', label: 'Update every (minutes)', type: 'number', min: 1, empty: 15 },
      { key: 'weekdaysOnly', label: 'Monday to Friday only', type: 'checkbox' },
    ],
    extra: (c, redraw) => c.source !== 'homeassistant' && el('div', { class: 'field wide' }, el('label', {}, 'Or upload an .ics file', el('input', {
      type: 'file', accept: '.ics,text/calendar', onchange: async (e) => {
        const file = e.target.files[0];
        if (!file) return;
        const { url } = await api('POST', `/api/calendars?name=${encodeURIComponent(file.name)}`, new Blob([file]));
        c.url = url;
        if (!c.name) c.name = file.name.replace(/\.ics$/i, '');
        redraw();
      },
    }))),
  },
  cameras: {
    one: 'camera', test: 'Test picture', job: 'watch',
    fresh: () => ({ name: '', type: 'reolink', host: '', https: false, channel: 1, username: 'admin', password: '', url: '', rtsp: '', entity: '', insecure: false, via: 'auto', refresh: 10,
      alert: { enabled: false, poll: false, types: ['person', 'vehicle', 'animal', 'package', 'doorbell'], entities: [], seconds: 20, sound: true } }),
    about: (c) => ({ reolink: `Reolink ${c.host}${c.channel > 1 ? `, channel ${c.channel}` : ''}`, rtsp: 'RTSP stream', snapshot: 'Picture address', homeassistant: c.entity })[c.type],
    fields: (c) => [
      { key: 'name', label: 'Name', placeholder: 'Front door' },
      { key: 'type', label: 'Kind', type: 'select', redraw: true, options: [['reolink', 'Reolink camera or NVR'], ['rtsp', 'RTSP video stream'], ['snapshot', 'Picture address'], ['homeassistant', 'Home Assistant camera']] },
      ...(c.type === 'reolink' ? [
        { key: 'host', label: 'IP address', placeholder: '192.168.1.40', help: 'Most battery cameras need a Home Hub or NVR.' },
        { key: 'channel', label: 'Channel', type: 'number', min: 1, empty: 1, help: '1 for a single camera. For an NVR, the camera’s number.' },
      ] : []),
      ...(c.type === 'snapshot' ? [{ key: 'url', label: 'Picture address', wide: true, placeholder: 'http://192.168.1.41/snapshot.jpg' }] : []),
      ...(c.type === 'homeassistant' ? [{ key: 'entity', label: 'Camera entity', list: 'entities', placeholder: 'camera.driveway' }] : [
        { key: 'username', label: 'User name', ...(c.type === 'reolink' && { help: 'The camera’s own login, often “admin”. Not your Reolink cloud account.' }) }, { key: 'password', label: 'Password', type: 'password' },
      ]),
      ...(['rtsp', 'snapshot'].includes(c.type) ? [{ key: 'rtsp', label: c.type === 'rtsp' ? 'Stream address' : 'Stream address for live video (optional)', wide: true, placeholder: 'rtsp://192.168.1.41:554/stream2', help: 'Use the smaller “sub” stream if there is one. Leave the password out: it is added for you.' }] : []),
      ...(c.type === 'reolink' ? [{ key: 'rtsp', label: 'Other stream address (optional)', wide: true, placeholder: 'Found by itself', help: 'Only needed if live video does not start.' }] : []),
      ...(c.type !== 'rtsp' ? [{ key: 'refresh', label: 'New picture every (seconds)', type: 'number', min: 1, empty: 10 }] : []),
      ...(c.type === 'reolink' ? [{ key: 'via', label: 'Connect with', type: 'select', options: [['auto', 'Whatever works'], ['web', 'Web access and RTSP only'], ['reolink', 'Reolink’s own protocol only']], help: 'Reolink’s own protocol (port 9000) helps when a camera has web access or RTSP turned off, or sends a faulty stream.' }, { key: 'https', label: 'Try https first', type: 'checkbox', help: 'Both http and https are tried either way.' }] : []),
      ...(c.type === 'snapshot' ? [{ key: 'insecure', label: 'Accept self-signed certificate', type: 'checkbox' }] : []),
    ],
    extra: (c, redraw) => {
      const box = el('div', { class: 'field wide' }, el('h2', {}, 'Alerts'));
      const f = (def) => field(c.alert, def.key, def, () => { changed(); if (def.redraw) redraw(); });
      box.append(f({ key: 'enabled', label: 'Open this camera when it sees something', type: 'checkbox', redraw: true, help: 'It does not need its own tile on the board.' }));
      if (c.alert.enabled) {
        const address = `${location.origin}/hook/${config.hookToken}/camera/${c.id}`;
        box.append(el('div', { class: 'fields' },
          f({ key: 'seconds', label: 'Show for (seconds)', type: 'number', min: 3, empty: 20 }), f({ key: 'sound', label: 'Play the camera’s sound', type: 'checkbox' })),
        el('p', {}, el('strong', {}, 'Push from the camera. '), 'In a Reolink camera’s web page, open Settings, Surveillance, Push, For developers, and add this address as a webhook. You can add ', el('code', {}, '?type=person'), ' or another type to each one.'),
        el('pre', {}, address));
        if (c.type === 'reolink') {
          box.append(f({ key: 'poll', label: 'This camera has no webhook option, so ask it every few seconds instead', type: 'checkbox', redraw: true }));
          if (c.alert.poll) box.append(f({ key: 'types', label: 'React to', type: 'checks', options: SIGHTINGS }));
        }
        if (config.homeassistant.url) {
          const list = { text: c.alert.entities.join(', ') };
          box.append(field(list, 'text', { label: 'Home Assistant sensors that also open it', wide: true, placeholder: 'binary_sensor.driveway_person', list: 'entities', help: 'Separate several with commas.' },
            () => { c.alert.entities = list.text.split(',').map((s) => s.trim()).filter(Boolean); changed(); }));
        }
        const result = el('p', { class: 'result', role: 'status' });
        box.append(el('div', { class: 'row' }, el('button', { type: 'button', onclick: async () => {
          if (dirty()) return say(result, 'Save first, then try the alert', false);
          try { await api('POST', '/api/test-alert', { camera: c.id }); say(result, 'Look at the board', true); } catch (e) { say(result, e.message, false); }
        } }, 'Show on board now'), result));
      }
      return box;
    },
  },
  entities: {
    one: 'entity',
    fresh: () => ({ entity: '', name: '', control: false }),
    label: (e) => e.name || entities.find((x) => x.id === e.entity)?.name || e.entity,
    about: (e) => entities.find((x) => x.id === e.entity)?.state ?? e.entity,
    fields: (e) => [
      { key: 'entity', label: 'Entity', list: 'entities', placeholder: 'sensor.living_room_temperature' }, { key: 'name', label: 'Name on the board (optional)' },
      ...(status.controllable.includes(e.entity.split('.')[0]) ? [{ key: 'control', label: 'Can be switched from the board', type: 'checkbox', help: 'Anyone at the screen can then use it.' }] : []),
    ],
    refreshOn: 'entity',
  },
  feeds: {
    one: 'news source', test: 'Test', job: 'news', fresh: () => ({ name: '', url: '' }), about: (f) => f.url,
    fields: () => [{ key: 'name', label: 'Name' }, { key: 'url', label: 'RSS address', wide: true, list: 'feeds', placeholder: 'https://…/rss.xml' }],
  },
  devices: {
    one: 'device', test: 'Test', job: 'device', fresh: () => ({ name: '', check: 'host', host: '', port: null, url: '', insecure: false }), about: (d) => d.url || d.host,
    fields: (d) => [
      { key: 'name', label: 'Name', placeholder: 'Printer' },
      { key: 'check', label: 'Check that', type: 'select', redraw: true, options: [['host', 'the device is on'], ['port', 'a port is open'], ['web', 'a web page answers']] },
      ...(d.check === 'web' ? [{ key: 'url', label: 'Web address', placeholder: 'http://192.168.1.10:8080' }, { key: 'insecure', label: 'Accept self-signed certificate', type: 'checkbox' }] : [{ key: 'host', label: 'IP address or name', placeholder: '192.168.1.30' }]),
      ...(d.check === 'port' ? [{ key: 'port', label: 'Port', type: 'number', min: 1, max: 65535 }] : []),
    ],
  },
  metrics: {
    one: 'number', test: 'Test', job: 'metric',
    fresh: () => ({ name: '', source: 'manual', value: null, url: '', token: '', query: '', path: '', db: '', entity: '', insecure: false, refresh: 60, prefix: '', unit: '', decimals: 0, min: 0, max: 100, target: null }),
    about: (m) => ({ manual: m.value, rest: m.url, graphql: m.url, influx: m.url, homeassistant: m.entity })[m.source],
    fields: (m) => [
      { key: 'name', label: 'Name', placeholder: 'Orders today' },
      { key: 'source', label: 'Comes from', type: 'select', redraw: true, options: [['manual', 'Typed in here'], ['homeassistant', 'Home Assistant'], ['rest', 'REST API'], ['graphql', 'GraphQL API'], ['influx', 'InfluxDB']] },
      ...(m.source === 'manual' ? [{ key: 'value', label: 'Value', type: 'number' }] : []),
      ...(m.source === 'homeassistant' ? [{ key: 'entity', label: 'Entity', list: 'entities', placeholder: 'sensor.power' }] : []),
      ...(['rest', 'graphql', 'influx'].includes(m.source) ? [{ key: 'url', label: 'Address', wide: true, placeholder: m.source === 'influx' ? 'http://192.168.1.20:8086' : 'https://api.example.com/today' }, { key: 'token', label: 'Access token (optional)', type: 'password' }] : []),
      ...(m.source === 'influx' ? [{ key: 'db', label: 'Database, or organisation for Flux' }] : []),
      ...(['graphql', 'influx'].includes(m.source) ? [{ key: 'query', label: 'Query', type: 'textarea', code: true, placeholder: m.source === 'influx' ? 'SELECT mean("value") FROM "power" WHERE time > now() - 24h GROUP BY time(15m)' : '{ orders { total } }' }] : []),
      ...(['rest', 'graphql'].includes(m.source) ? [{ key: 'path', label: 'Where the number is', placeholder: 'data.items[0].total', help: 'A list of numbers makes a graph.' }] : []),
      ...(['rest', 'graphql', 'influx'].includes(m.source) ? [{ key: 'refresh', label: 'Update every (seconds)', type: 'number', min: 5, empty: 60 }, { key: 'insecure', label: 'Accept self-signed certificate', type: 'checkbox' }] : []),
      { key: 'prefix', label: 'Text before', placeholder: '$' }, { key: 'unit', label: 'Unit after', placeholder: 'kWh' }, { key: 'decimals', label: 'Decimals', type: 'number', min: 0, max: 6, step: 1, empty: 0 },
      { key: 'target', label: 'Target (optional)', type: 'number' }, { key: 'min', label: 'Gauge starts at', type: 'number', empty: 0 }, { key: 'max', label: 'Gauge ends at', type: 'number', empty: 100 },
    ],
  },
  countdowns: {
    one: 'countdown', fresh: () => ({ name: '', date: '', yearly: false }), about: (c) => c.date,
    fields: () => [{ key: 'name', label: 'Name', placeholder: 'Cottage trip' }, { key: 'date', label: 'Date', type: 'date' }, { key: 'yearly', label: 'Every year', type: 'checkbox' }],
  },
  messages: {
    one: 'message', fresh: () => ({ text: '' }), label: (m) => m.text.slice(0, 60), about: () => '', fields: () => [{ key: 'text', label: 'Message', type: 'textarea' }],
  },
};

const opened = new Set();

function listOf(kind) {
  const def = LISTS[kind];
  const box = el('div');
  function draw() {
    box.replaceChildren(...config[kind].map((item) => {
      const body = el('div');
      const problem = status.problems[`${def.job}:${item.id}`];
      const title = () => (def.label ? def.label(item) : item.name) || `New ${def.one}`;
      const heading = el('summary', {}, item.color && el('span', { class: 'swatch', style: `background:${item.color}` }), title(), el('small', {}, `${def.about(item) ?? ''}`), problem && el('small', { class: 'problem' }, problem));
      const drawBody = () => {
        const result = el('p', { class: 'result', role: 'status' });
        body.replaceChildren(
          el('div', { class: 'fields' }, def.fields(item).map((f) => field(item, f.key, f, () => { changed(); if (f.redraw) drawBody(); }))),
          def.extra?.(item, () => { changed(); drawBody(); }) || '',
          el('div', { class: 'row' },
            def.test && el('button', { onclick: async (e) => {
              const button = e.target;
              button.disabled = true;
              body.querySelector('.test-image')?.remove();
              say(result, 'Trying…', true);
              try {
                const r = await api('POST', '/api/test', { kind, id: item.id, config });
                say(result, r.message, r.ok);
                if (r.image) body.append(el('img', { class: 'test-image', src: r.image, alt: `Picture from ${item.name}` }));
              } catch (err) { say(result, err.message, false); }
              button.disabled = false;
            } }, def.test),
            el('button', { class: 'danger', onclick: () => { config[kind] = config[kind].filter((x) => x !== item); changed(); draw(); } }, `Remove ${def.one}`), result),
        );
        if (def.refreshOn) body.querySelector('input').addEventListener('change', drawBody);
      };
      drawBody();
      return el('details', { class: 'item', open: opened.has(item.id), ontoggle: (e) => { if (e.target.open) opened.add(item.id); else opened.delete(item.id); } }, heading, body);
    }), el('button', { onclick: () => {
      const item = { id: newId(), ...def.fresh() };
      config[kind].push(item);
      opened.add(item.id);
      changed(); draw();
      box.querySelector('details:last-of-type input, details:last-of-type textarea')?.focus();
    } }, `Add a ${def.one}`.replace('a entity', 'an entity')));
  }
  draw();
  return box;
}

const group = (obj, defs, redraw) => el('div', { class: 'fields' }, defs.map((d) => field(obj, d.key, d, () => { changed(); if (d.redraw) redraw(); })));

// --- Pages --------------------------------------------------------------------------------

const zones = Intl.supportedValuesOf?.('timeZone') ?? [];

/** Pictures are made smaller here, which saves the TV work and drops hidden location data. */
async function shrink(file, side, type = 'image/jpeg') {
  const bitmap = await createImageBitmap(file);
  const scale = Math.min(1, side / Math.max(bitmap.width, bitmap.height));
  const canvas = el('canvas', { width: Math.round(bitmap.width * scale), height: Math.round(bitmap.height * scale) });
  canvas.getContext('2d').drawImage(bitmap, 0, 0, canvas.width, canvas.height);
  return new Promise((done, fail) => canvas.toBlob((b) => (b ? done(b) : fail(new Error('That picture could not be read'))), type, 0.88));
}

const PAGES = {
  layout: ['Layout', (page) => {
    const redraw = () => show('layout');
    const image = el('img', { class: 'shot', hidden: true, alt: 'What the board shows now' });
    const note = el('p', { class: 'help' });
    const refresh = async () => {
      try {
        const res = await fetch(`/api/screen.jpg?${Date.now()}`);
        if (!res.ok) throw new Error((await res.json()).error);
        URL.revokeObjectURL(image.src);
        image.src = URL.createObjectURL(await res.blob());
        image.hidden = false;
        note.textContent = '';
      } catch (e) { image.hidden = true; note.textContent = e.message; }
    };
    page.append(el('h1', {}, 'Layout'),
      group(config.screen, [{ key: 'orientation', label: 'Screen', type: 'select', options: [['landscape', 'Landscape'], ['portrait', 'Portrait']], redraw: true },
        ...(config.screen.orientation === 'portrait' ? [{ key: 'turnLeft', label: 'Turn the picture the other way', type: 'checkbox', help: 'If the board is upside down on your wall.' }] : [])], redraw),
      el('br'), layouts(),
      el('div', { class: 'row' }, el('h2', {}, 'On the board now'), el('button', { class: 'link', onclick: refresh }, 'Refresh')), image, note);
    refresh();
  }],
  look: ['Look and night', (page) => {
    const s = config.screen;
    page.append(el('h1', {}, 'Look and night'), group(s, [
      { key: 'theme', label: 'Theme', type: 'select', options: [['dark', 'Dark'], ['light', 'Light'], ['sand', 'Sand']] },
      { key: 'style', label: 'Tiles', type: 'select', options: [['float', 'Floating cards'], ['lines', 'Thin lines']] },
      { key: 'margin', label: 'Space around the edge (percent)', type: 'number', min: 0, max: 6, empty: 1, help: 'Raise this if your TV cuts off the edges.' },
      { key: 'sound', label: 'Allow sound for camera alerts', type: 'checkbox' },
    ]), el('div', { class: 'fields' }, field({ on: Boolean(s.accent) }, 'on', { label: 'Use my own accent colour', type: 'checkbox' }, function () { s.accent = s.accent ? '' : '#ff8f70'; changed(); show('look'); }),
      s.accent && field(s, 'accent', { label: 'Accent colour', type: 'color' }, changed)),
    el('h2', {}, 'Night'), el('p', { class: 'help' }, 'A camera alert wakes the board, and it goes dark again afterwards.'),
    group(s.night, [{ key: 'enabled', label: 'Go dark at night', type: 'checkbox', redraw: true }, ...(s.night.enabled ? [
      { key: 'from', label: 'From', type: 'time' }, { key: 'to', label: 'To', type: 'time' }, { key: 'mode', label: 'Show', type: 'select', options: [['clock', 'A dim clock'], ['off', 'Nothing, just black']] }] : [])], () => show('look')));
  }],
  calendars: ['Calendars', (page) => page.append(el('h1', {}, 'Calendars'), el('p', {}, 'Add the ICS link of any calendar. The board only reads calendars and never changes them.'), listOf('calendars'),
    el('h2', {}, 'Week'), group(config, [{ key: 'weekStart', label: 'Weeks start on', type: 'select', options: [[1, 'Monday'], [7, 'Sunday'], [6, 'Saturday']] }]),
    el('h2', {}, 'Countdowns'), listOf('countdowns'))],
  cameras: ['Cameras', (page) => page.append(el('h1', {}, 'Cameras'), el('p', {}, 'The board talks straight to your cameras on your own network. Nothing goes through the cloud.'), el('h2', {}, 'Add from a Reolink NVR or camera'), reolink(), el('h2', {}, 'Your cameras'), listOf('cameras'))],
  homeassistant: ['Home Assistant', (page) => {
    const ha = config.homeassistant;
    const link = status.homeassistant;
    const words = { off: 'Not set up', connecting: 'Connecting…', connected: `Connected. ${link.entities} entities.`, error: link.message }[link.link];
    page.append(el('h1', {}, 'Home Assistant'), el('p', {}, 'A direct connection on your own network, for sensors, switches, cameras, calendars, weather and alerts.'),
      el('p', { class: `result ${link.link === 'connected' ? 'ok' : link.link === 'error' ? 'bad' : ''}`, role: 'status' }, words),
      group(ha, [{ key: 'url', label: 'Address', placeholder: 'http://192.168.1.20:8123', help: 'Use the IP address if the name does not work.' },
        { key: 'token', label: 'Long-lived access token', type: 'password', help: 'In Home Assistant: your profile, Security, Long-lived access tokens, Create token.' },
        { key: 'insecure', label: 'Accept self-signed certificate', type: 'checkbox' }]),
      el('h2', {}, 'Entities on the board'), el('p', { class: 'help' }, 'These appear in the Home Assistant tile. For a graph or gauge, add the sensor under Numbers.'), listOf('entities'),
      el('h2', {}, 'Let Home Assistant control the board'),
      el('p', {}, 'Paste this into Home Assistant’s configuration.yaml and restart it. Automations and voice commands can then open a camera, show a message or turn the board dark.'),
      el('pre', {}, haYaml()));
  }],
  weather: ['Weather and time', (page) => {
    const w = config.weather;
    const results = el('div', { class: 'row' });
    const search = el('input', { 'aria-label': 'Town or city', placeholder: 'Town or city' });
    page.append(el('h1', {}, 'Weather and time'), group(w, [{ key: 'source', label: 'Weather from', type: 'select', redraw: true, options: [['direct', 'Open-Meteo (internet)'], ['homeassistant', 'Home Assistant (local)']] },
      ...(w.source === 'homeassistant' ? [{ key: 'entity', label: 'Weather entity', list: 'entities', placeholder: 'weather.home' }] : [])], () => show('weather')),
    el('h2', {}, 'Location'), el('p', {}, config.location.lat === null ? 'No location chosen yet.' : `${config.location.name} (${config.location.lat.toFixed(2)}, ${config.location.lon.toFixed(2)})`),
    el('form', { class: 'row', onsubmit: async (e) => {
      e.preventDefault();
      try {
        const found = await api('GET', `/api/places?q=${encodeURIComponent(search.value)}`);
        results.replaceChildren(...(found.length ? found.map((p) => el('button', { onclick: () => {
          config.location = { name: p.name, lat: p.lat, lon: p.lon };
          if (p.timezone) config.timezone = p.timezone;
          changed(); show('weather');
        } }, `${p.name}, ${p.detail}`)) : [el('p', {}, 'No place found with that name')]));
      } catch (err) { results.replaceChildren(el('p', { class: 'problem' }, err.message)); }
    } }, el('div', { style: 'width:min(20rem,100%)' }, search), el('button', {}, 'Search')), el('br'), results,
    group(config.location, [{ key: 'name', label: 'Name on the board' }]),
    el('h2', {}, 'Units and time'), group(config, [{ key: 'units', label: 'Units', type: 'select', options: [['metric', 'Celsius and km/h'], ['imperial', 'Fahrenheit and mph']] },
      { key: 'clock24', label: '24-hour clock', type: 'checkbox' }, { key: 'timezone', label: 'Time zone', list: 'zones', placeholder: 'Same as the device' }]));
  }],
  news: ['News and messages', (page) => page.append(el('h1', {}, 'News and messages'), el('h2', {}, 'News'), el('p', { class: 'help' }, 'Any RSS or Atom feed works.'), listOf('feeds'),
    el('h2', {}, 'Messages'), listOf('messages'), el('h2', {}, 'Quote of the day'), quotes())],
  photos: ['Photos and logo', (page) => {
    page.append(el('h1', {}, 'Photos and logo'), el('h2', {}, 'Immich albums'), immich(), el('h2', {}, 'Photos on the board'));
    const grid = el('ul', { class: 'photos' });
    const result = el('p', { class: 'result', role: 'status' });
    const draw = (names) => grid.replaceChildren(...names.map((n) => el('li', {}, el('img', { src: `/api/photos/${n}`, alt: '', loading: 'lazy' }), el('button', { class: 'link danger', onclick: async () => draw(await api('DELETE', `/api/photos/${n}`)) }, 'Remove'))));
    const upload = async (files, send) => {
      let done = 0;
      for (const f of files) {
        say(result, `Sending ${++done} of ${files.length}…`, true);
        try { await send(f); } catch (e) { say(result, `${f.name}: ${e.message}`, false); return; }
      }
      say(result, 'Done', true);
    };
    page.append(el('p', {}, 'These are stored on the board itself.'),
      el('label', {}, 'Add photos', el('input', { type: 'file', accept: 'image/*', multiple: true, onchange: (e) => upload([...e.target.files], async (f) => draw(await api('POST', '/api/photos', await shrink(f, 1920)))) })), result, grid,
      el('h2', {}, 'Logo'), el('label', {}, 'Choose a logo', el('input', { type: 'file', accept: 'image/*', onchange: (e) => upload([...e.target.files], async (f) => api('POST', '/api/logo', await shrink(f, 1024, 'image/png'))) })),
      el('p', {}, el('button', { class: 'link danger', onclick: () => api('DELETE', '/api/logo').then(() => say(result, 'Logo removed', true)) }, 'Remove logo')),
      el('h2', {}, 'Welcome text'), group(config, [{ key: 'welcome', label: 'Shown when there is no logo or message' }]));
    api('GET', '/api/photos').then(draw);
  }],
  devices: ['Devices', (page) => page.append(el('h1', {}, 'Devices'), el('p', {}, 'See at a glance whether the printer, router or server is up.'), listOf('devices'))],
  numbers: ['Numbers', (page) => page.append(el('h1', {}, 'Numbers'), el('p', {}, 'Show any number as a figure, a graph over time or a gauge.'), listOf('metrics'))],
  system: ['Backup and access', (page) => {
    const result = el('p', { class: 'result', role: 'status' });
    page.append(el('h1', {}, 'Backup and access'), el('p', {}, `Mantelboard ${status.version ?? ''}`), result,
      el('h2', {}, 'Backup'), el('p', {}, 'The file holds your settings, with camera passwords and tokens, so keep it somewhere private. Photos and uploaded calendars are not included. Restore it on another TV to copy this board.'),
      el('div', { class: 'row' }, el('a', { href: '/api/backup', download: '' }, 'Download backup')), el('br'),
      el('label', {}, 'Restore from a backup', el('input', { type: 'file', accept: '.json', onchange: async (e) => {
        try {
          await api('POST', '/api/restore', JSON.parse(await e.target.files[0].text()));
          await load(); show('system'); say(document.querySelector('#page .result'), 'Restored', true);
        } catch (err) { say(result, err instanceof SyntaxError ? 'That is not a backup file' : err.message, false); }
      } })),
      el('h2', {}, 'Start by itself after a power cut'), el('p', {}, status.canStartAtBoot ? 'Allowed on this device.' : 'On the device, open Android settings, Apps, Special app access, Display over other apps, and allow Mantelboard. Android needs this before an app may open itself.'),
      el('h2', {}, 'Who can change settings'), el('p', {}, 'Any browser that has typed the code from the board. This signs all of them out, including this one.'),
      el('button', { onclick: async () => { await api('POST', '/api/sign-out-all'); location.reload(); } }, 'Sign out every browser'));
  }],
};

let editing = 0;

/** A tab for each layout, with the editor for the chosen one. */
function layouts() {
  const screen = config.screen;
  const all = layoutsOf(screen);
  editing = Math.min(editing, all.length - 1);
  const layout = all[editing];
  const title = (l, i) => l.name || `Layout ${i + 1}`;
  const open = (i) => { editing = i; show('layout'); };
  const tabs = el('div', { class: 'row tabs', role: 'group', 'aria-label': 'Layouts' }, all.map((l, i) => el('button', { 'aria-pressed': String(i === editing), onclick: () => open(i) }, title(l, i))),
    el('button', { class: 'link', onclick: () => { screen.more.push({ id: newId(), name: '', tiles: [] }); changed(); open(all.length); } }, 'Add a layout'));
  // The first layout is part of the screen itself, so moving means trading contents.
  const swap = (to) => {
    const other = all[to];
    [layout.name, other.name] = [other.name, layout.name];
    [layout.tiles, other.tiles] = [other.tiles, layout.tiles];
    changed(); open(to);
  };
  const remove = () => {
    for (let i = editing; i < all.length - 1; i++) { all[i].name = all[i + 1].name; all[i].tiles = all[i + 1].tiles; }
    screen.more.pop();
    changed(); open(Math.max(0, editing - 1));
  };
  return el('div', {}, tabs,
    all.length > 1
      ? el('p', { class: 'help' }, 'Press left and right on the remote, or swipe on a tablet, to change layouts. Up and down go through any Home Assistant switches.')
      : el('p', { class: 'help' }, 'Add another layout to change between them with left and right on the remote.'),
    all.length > 1 && el('div', { class: 'fields' }, field(layout, 'name', { label: 'Name of this layout', placeholder: title(layout, editing) }, () => { changed(); tabs.children[editing].textContent = title(layout, editing); })),
    all.length > 1 && el('div', { class: 'row tabs' }, el('button', { disabled: editing === 0, onclick: () => swap(editing - 1) }, 'Move earlier'), el('button', { disabled: editing === all.length - 1, onclick: () => swap(editing + 1) }, 'Move later'),
      el('button', { class: 'danger', onclick: remove }, 'Remove this layout')),
    el('br'), layoutEditor(config, layout, presets, changed));
}

/** Opens a page again with a message on it. */
function openWith(page, message) {
  show(page);
  say(document.querySelector('#page .result'), message, true);
}

/** Finds Reolink devices, then lists the cameras of the chosen one. */
function reolink() {
  const known = config.cameras.find((c) => c.type === 'reolink' && c.host);
  const login = { host: known?.host ?? '', username: known?.username ?? 'admin', password: '' };
  const result = el('p', { class: 'result', role: 'status' });
  const form = el('div');
  const list = el('div');
  const drawForm = () => form.replaceChildren(group(login, [
    { key: 'host', label: 'Address', placeholder: '192.168.1.50', help: 'Of the NVR or the camera.' },
    { key: 'username', label: 'User name' },
    { key: 'password', label: 'Password', type: 'password', help: 'The device’s own login, not your Reolink cloud account. Leave empty if one of its cameras is already saved here.' }]));
  const busy = (message, work) => async (e) => {
    const button = e.target;
    button.disabled = true;
    list.replaceChildren();
    say(result, message, true);
    try { await work(); } catch (err) { say(result, err.message, false); }
    button.disabled = false;
  };
  const find = busy('Looking around your network. This takes a few seconds…', async () => {
    const hosts = await api('POST', '/api/reolink/find', {});
    if (!hosts.length) return say(result, 'No Reolink device answered. If yours is on another network, type its address.', false);
    login.host = hosts[0];
    drawForm();
    say(result, hosts.length === 1 ? `Found one at ${hosts[0]}. Type its password, then list its cameras.` : `Found ${hosts.length}. Choose one, type its password, then list its cameras.`, true);
    if (hosts.length > 1) list.replaceChildren(el('div', { class: 'row' }, hosts.map((h) => el('button', { onclick: () => { login.host = h; drawForm(); form.querySelector('input[type=password]').focus(); } }, h))));
  });
  const listCameras = busy('Signing in…', async () => {
    const device = await api('POST', '/api/reolink/cameras', login);
    const have = (c) => config.cameras.some((x) => x.type === 'reolink' && x.host === device.host && x.channel === c.channel);
    const fresh = device.cameras.filter((c) => !have(c));
    if (!fresh.length) return say(result, device.cameras.length ? `Every camera of ${device.name} is already in your list` : `${device.name} has no cameras`, true);
    const box = { channels: fresh.filter((c) => c.online).map((c) => c.channel) };
    say(result, `Connected to ${device.name}`, true);
    list.replaceChildren(
      field(box, 'channels', { label: 'Cameras to add', type: 'checks', options: fresh.map((c) => [c.channel, `${c.name}${c.online ? '' : ' (offline)'}`]) }, () => {}),
      el('br'), el('button', { onclick: () => {
        const chosen = fresh.filter((c) => box.channels.includes(c.channel));
        config.cameras.push(...chosen.map((c) => ({ ...LISTS.cameras.fresh(), id: newId(), name: c.name, host: device.host, channel: c.channel, username: login.username.trim(), password: login.password || MASK })));
        changed();
        openWith('cameras', `Added ${chosen.length}. Press Save to keep them, then choose them in a camera tile.`);
      } }, 'Add the ticked cameras'));
  });
  drawForm();
  return el('div', {}, form, el('div', { class: 'row' }, el('button', { onclick: find }, 'Search my network'), el('button', { onclick: listCameras }, 'List its cameras')), result, list);
}

/** Connects to Immich and lets the person tick albums. */
function immich() {
  const c = config.immich;
  const result = el('p', { class: 'result', role: 'status' });
  const list = el('div');
  let albums = config.albums.map((a) => ({ ...a }));
  const draw = () => {
    const box = { ids: config.albums.map((a) => a.id) };
    const label = (a) => {
      const problem = status.problems[`album:${a.id}`];
      return `${a.name}${a.count === undefined ? '' : ` (${a.count})`}${problem ? `: ${problem}` : ''}`;
    };
    list.replaceChildren(albums.length ? field(box, 'ids', { label: 'Albums to show', type: 'checks', options: albums.map((a) => [a.id, label(a)]), help: 'New photos in these albums appear within half an hour. Videos are left out.' }, () => {
      config.albums = albums.filter((a) => box.ids.includes(a.id)).map(({ id, name }) => ({ id, name }));
      changed();
    }) : '');
  };
  draw();
  return el('div', {}, el('p', {}, 'Show photos straight from your own Immich server. The board only reads them.'),
    group(c, [{ key: 'url', label: 'Address', placeholder: 'http://192.168.1.20:2283' },
      { key: 'key', label: 'API key', type: 'password', help: 'In Immich: Account settings, API keys, New API key. It needs only album.read, asset.read and asset.view.' },
      { key: 'insecure', label: 'Accept self-signed certificate', type: 'checkbox' }]),
    el('div', { class: 'row' }, el('button', { onclick: async (e) => {
      const button = e.target;
      button.disabled = true;
      say(result, 'Looking…', true);
      try {
        const found = await api('POST', '/api/immich/albums', config);
        // An album that is gone stays listed, so that it can be unticked.
        albums = [...found, ...config.albums.filter((a) => !found.some((f) => f.id === a.id))];
        say(result, found.length ? 'Connected. Tick the albums to show, then save.' : 'Connected, but this account has no albums yet', true);
        draw();
      } catch (err) { say(result, err.message, false); }
      button.disabled = false;
    } }, 'Find my albums'), result), list);
}

function quotes() {
  const list = { text: config.quotes.map((q) => (q.by ? `${q.text} | ${q.by}` : q.text)).join('\n') };
  return field(list, 'text', { label: 'Your own quotes', type: 'textarea', placeholder: 'We must cultivate our garden. | Voltaire', help: 'One on each line, with the author after a | sign. Leave empty to use the built-in ones.' }, () => {
    config.quotes = list.text.split('\n').filter((l) => l.trim()).map((l) => { const [text, by = ''] = l.split('|'); return { text: text.trim(), by: by.trim() }; });
    changed();
  });
}

function haYaml() {
  const base = `${location.origin}/hook/${config.hookToken}`;
  return `rest_command:
  board_camera:
    url: "${base}/camera/{{ camera | urlencode }}?seconds={{ seconds | default(30) }}"
  board_message:
    url: "${base}/message"
    method: post
    content_type: application/json
    payload: '{{ {"text": text, "seconds": seconds | default(20)} | to_json }}'
  board_screen:
    url: "${base}/screen?state={{ state }}"   # on, off or auto
  board_dismiss:
    url: "${base}/dismiss"

# Example: "Hey, show me the front door"
automation:
  - alias: "Show the front door on the board"
    triggers:
      - trigger: conversation
        command: "show [me] the front door"
    actions:
      - action: rest_command.board_camera
        data:
          camera: "Front door"`;
}

function show(name) {
  stale = false;
  current = PAGES[name] ? name : 'layout';
  const page = $('#page');
  page.replaceChildren();
  PAGES[current][1](page);
  drawNav();
}

const JOBS = { calendar: 'calendars', watch: 'cameras', news: 'news', device: 'devices', metric: 'numbers', weather: 'weather', homeassistant: 'homeassistant' };

function drawNav() {
  const flagged = new Set(Object.keys(status.problems).map((k) => JOBS[k.split(':')[0]]));
  $('nav ul').replaceChildren(...Object.entries(PAGES).map(([k, [label]]) => el('li', {}, el('a', { href: `#${k}`, 'aria-current': k === current ? 'page' : null }, label,
    flagged.has(k) && el('span', { class: 'flag', role: 'img', 'aria-label': 'needs attention' })))));
}

function datalist(id, options) {
  document.getElementById(id)?.remove();
  document.body.append(el('datalist', { id }, options.map(([value, label]) => el('option', { value }, label ?? ''))));
}

/** Pages that hold a search or a half-filled form, which a redraw would throw away. */
const KEEP = ['layout', 'cameras', 'photos', 'weather'];
let stale = false;

async function refreshStatus() {
  const before = JSON.stringify([status.homeassistant, status.problems]);
  status = await api('GET', '/api/status');
  if (status.homeassistant.link === 'connected' && entities.length !== status.homeassistant.entities) {
    entities = await api('GET', '/api/entities');
    datalist('entities', entities.map((e) => [e.id, e.name]));
  }
  if (JSON.stringify([status.homeassistant, status.problems]) !== before) { stale = true; drawNav(); }
  // Do not redraw a page while someone is typing in it. The next round tries again.
  const page = $('#page');
  const busy = page.contains(document.activeElement) && document.activeElement !== page;
  if (stale && current && !busy && !KEEP.includes(current)) show(current);
}

async function load() {
  config = await api('GET', '/api/config');
  saved = structuredClone(config);
  showSave();
}

async function start() {
  [presets] = await Promise.all([fetch('/presets.json').then((r) => r.json()), load()]);
  await refreshStatus();
  datalist('zones', zones.map((z) => [z]));
  datalist('feeds', [['https://feeds.bbci.co.uk/news/world/rss.xml', 'BBC World'], ['https://www.cbc.ca/webfeed/rss/rss-topstories', 'CBC Top Stories'], ['https://feeds.npr.org/1001/rss.xml', 'NPR News'], ['https://www.theguardian.com/world/rss', 'The Guardian World']]);
  $('#signin').hidden = true;
  $('#app').hidden = false;
  show(location.hash.slice(1));
  addEventListener('hashchange', () => { show(location.hash.slice(1)); $('#page').focus(); scrollTo(0, 0); });
  setInterval(() => refreshStatus().catch(() => {}), 4000);
}

$('#save').addEventListener('click', async (e) => {
  const message = $('#savebar span');
  e.target.disabled = true;
  try {
    config = await api('PUT', '/api/config', config);
    saved = structuredClone(config);
    message.textContent = 'You have changes that are not saved.';
    showSave();
    show(current);
    setTimeout(() => refreshStatus().catch(() => {}), 1200);
  } catch (err) {
    if (err.status === 401) location.reload();
    message.textContent = `Not saved: ${err.message}`;
  }
  e.target.disabled = false;
});
$('#undo').addEventListener('click', () => { config = structuredClone(saved); showSave(); show(current); });
addEventListener('beforeunload', (e) => { if (config && dirty()) e.preventDefault(); });

async function signIn(code) {
  try {
    await api('POST', '/api/session', { code });
    history.replaceState(null, '', '/');
    await start();
  } catch (e) { say($('#signin .result'), e.message, false); }
}
$('#signin form').addEventListener('submit', (e) => { e.preventDefault(); signIn($('#code').value); });

const fromQr = location.hash.match(/^#code=(\d{6})$/)?.[1];
const session = await api('GET', '/api/session').catch((e) => { say($('#signin .result'), e.message, false); return {}; });
if (session.signedIn) { if (fromQr) history.replaceState(null, '', '/'); await start(); } else {
  $('#signin').hidden = false;
  $('#code').focus();
  if (fromQr) await signIn(fromQr);
}
