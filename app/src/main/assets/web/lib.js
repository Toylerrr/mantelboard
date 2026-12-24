// Small helpers for building the page. Text always goes in as text, never as HTML.
export function el(tag, props = {}, ...children) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (v === undefined || v === null || v === false) continue;
    if (k.startsWith('on')) node.addEventListener(k.slice(2), v);
    else if (k in node && k !== 'list' && typeof v !== 'string') node[k] = v;
    else if (k === 'class') node.className = v;
    else if (k === 'value') node.value = v;
    else node.setAttribute(k, v === true ? '' : v);
  }
  node.append(...children.flat().filter((c) => c !== null && c !== undefined && c !== false));
  return node;
}

export class ApiError extends Error {
  constructor(message, status) { super(message); this.status = status; }
}

export async function api(method, path, body) {
  const raw = body instanceof Blob;
  let res;
  try {
    res = await fetch(path, {
      method,
      headers: body === undefined || raw ? {} : { 'content-type': 'application/json' },
      body: raw ? body : JSON.stringify(body),
    });
  } catch {
    throw new ApiError('The board did not answer. Is it on, with Mantelboard open?', 0);
  }
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new ApiError(data.error || 'Something went wrong', res.status);
  return data;
}

export const newId = () => Array.from(crypto.getRandomValues(new Uint8Array(5)), (b) => b.toString(16).padStart(2, '0')).join('');

let count = 0;

/**
 * One labelled input bound to obj[key].
 * type: text, password, number, checkbox, select, color, date, time, textarea, checks.
 */
export function field(obj, key, def, changed) {
  const id = `f${++count}`;
  const set = (v) => { obj[key] = v; changed(def); };
  const help = def.help && el('span', { class: 'help', id: `${id}h` }, def.help);
  const common = { id, 'aria-describedby': help ? `${id}h` : null, placeholder: def.placeholder };
  let input;
  if (def.type === 'checkbox') {
    input = el('input', { ...common, type: 'checkbox', checked: Boolean(obj[key]), onchange: () => set(input.checked) });
    return el('div', { class: 'field check' }, input, el('div', {}, el('label', { for: id }, def.label), help && el('br'), help));
  }
  if (def.type === 'checks') {
    const chosen = new Set(obj[key] ?? []);
    const boxes = def.options.map(([value, label]) => el('label', {}, el('input', {
      type: 'checkbox', checked: chosen.has(value),
      onchange: (e) => { if (e.target.checked) chosen.add(value); else chosen.delete(value); set(def.options.map((o) => o[0]).filter((v) => chosen.has(v))); },
    }), label));
    return el('div', { class: 'field wide', role: 'group', 'aria-labelledby': id }, el('span', { class: 'label', id }, def.label), el('div', { class: 'checks' }, boxes.length ? boxes : el('span', { class: 'help' }, def.empty ?? 'None yet')), help);
  }
  if (def.type === 'select') {
    input = el('select', { ...common, onchange: () => set(def.options.find(([v]) => String(v) === input.value)[0]) },
      def.options.map(([value, label]) => el('option', { value: String(value), selected: String(value) === String(obj[key] ?? def.options[0][0]) }, label)));
  } else if (def.type === 'textarea') {
    input = el('textarea', { ...common, spellcheck: def.code ? 'false' : null, oninput: () => set(input.value) });
    input.value = obj[key] ?? '';
  } else {
    input = el('input', {
      ...common, type: def.type ?? 'text', min: def.min, max: def.max, step: def.type === 'number' ? (def.step ?? 'any') : null, list: def.list,
      autocomplete: def.type === 'password' ? 'new-password' : 'off', spellcheck: 'false',
      oninput: () => set(def.type === 'number' ? (input.value === '' ? (def.empty ?? null) : Number(input.value)) : input.value),
    });
    input.value = obj[key] ?? '';
    // A masked secret is replaced as a whole, not edited.
    if (def.type === 'password') input.addEventListener('focus', () => input.select());
  }
  return el('div', { class: `field${def.wide || def.type === 'textarea' ? ' wide' : ''}` }, el('label', { for: id }, def.label), input, help);
}
