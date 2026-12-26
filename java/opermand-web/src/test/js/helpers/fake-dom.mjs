/**
 * Shared minimal DOM double for Node.js unit tests under {@code src/test/js}.
 */
export class FakeElement {
  /**
   * @param {string} tag
   */
  constructor(tag) {
    this.tagName = tag.toUpperCase();
    /** @type {any[]} */
    this.children = [];
    /** @type {FakeElement | null} */
    this.parentNode = null;
    /** @type {Map<string, string>} */
    this.attributes = new Map();
    /** @type {Record<string, any>} */
    this.dataset = {};
    this.disabled = false;
    this.isConnected = true;
    /** @type {Map<string, Array<(ev: any) => any>>} */
    this.listeners = new Map();
    this.value = '';
    this.checked = false;
    this.open = false;
    this.textContent = '';
    this.className = '';
    this.href = '';
    this.type = '';
    this.id = '';
    this.hidden = false;
    this.lang = '';
    this.focused = false;
    this.focusCount = 0;
    this.focusCalls = 0;
    this.selected = false;
    /** @type {any[]} */
    this.scrollCalls = [];
    const getClasses = () => String(this.className || '').split(/\s+/).filter(Boolean);
    const setClasses = classes => {
      this.className = classes.join(' ');
    };
    this.classList = {
      contains: cls => getClasses().includes(String(cls)),
      add: (...names) => {
        const classes = getClasses();
        for (const raw of names) {
          const name = String(raw);
          if (name && !classes.includes(name)) classes.push(name);
        }
        setClasses(classes);
      },
      remove: (...names) => {
        const drop = new Set(names.map(String));
        setClasses(getClasses().filter(c => !drop.has(c)));
      },
      toggle: (cls, force) => {
        const name = String(cls);
        const classes = getClasses();
        const has = classes.includes(name);
        const shouldHave = force === undefined ? !has : Boolean(force);
        if (shouldHave && !has) classes.push(name);
        else if (!shouldHave && has) classes.splice(classes.indexOf(name), 1);
        setClasses(classes);
        return shouldHave;
      },
    };
  }

  get childElementCount() {
    return this.children.filter(c => c instanceof FakeElement).length;
  }

  get firstElementChild() {
    return this.children.find(c => c instanceof FakeElement) ?? null;
  }

  get lastElementChild() {
    return this.children.filter(c => c instanceof FakeElement).at(-1) ?? null;
  }

  setAttribute(k, v) {
    const str = String(v);
    this.attributes.set(k, str);
    if (k === 'id') this.id = str;
    if (k === 'value') this.value = str;
    if (k === 'href') this.href = str;
    if (k === 'type') this.type = str;
    if (k === 'hidden') this.hidden = true;
  }

  getAttribute(k) {
    return this.attributes.get(k) ?? null;
  }

  removeAttribute(k) {
    this.attributes.delete(k);
    if (k === 'id') this.id = '';
    if (k === 'hidden') this.hidden = false;
  }

  addEventListener(type, fn) {
    const list = this.listeners.get(type) ?? [];
    list.push(fn);
    this.listeners.set(type, list);
  }

  removeEventListener(type, fn) {
    const list = this.listeners.get(type);
    if (!list) return;
    this.listeners.set(type, list.filter(item => item !== fn));
  }

  async click() {
    if (this.disabled) return;
    await this.dispatch('click');
  }

  async dispatch(type, ev = {}) {
    const list = [...(this.listeners.get(type) ?? [])];
    const event = {
      prevented: false,
      preventDefault() {
        this.prevented = true;
      },
      currentTarget: this,
      ...ev,
    };
    for (const fn of list) {
      await fn(event);
    }
    return event;
  }

  append(...nodes) {
    for (const node of nodes) {
      if (node instanceof FakeElement) node.parentNode = this;
      this.children.push(node);
    }
  }

  replaceChildren(...nodes) {
    for (const old of this.children) {
      if (old instanceof FakeElement) old.parentNode = null;
    }
    this.children = [];
    this.append(...nodes);
  }

  remove() {
    if (this.parentNode) {
      this.parentNode.children = this.parentNode.children.filter(c => c !== this);
      this.parentNode = null;
    }
    this.isConnected = false;
  }

  focus() {
    this.focused = true;
    this.focusCount += 1;
    this.focusCalls += 1;
  }

  blur() {
    this.focused = false;
  }

  select() {
    this.selected = true;
  }

  scrollIntoView(opts) {
    this.scrollCalls.push(opts ?? {});
  }

  matchesSelector(selector) {
    let rest = String(selector).trim();
    if (!rest) return false;
    const attrMatches = [];
    rest = rest.replace(/\[([^=\]]+)(?:="([^"]*)")?]/g, (_m, attr, val) => {
      attrMatches.push({ attr: attr.trim(), val });
      return '';
    });
    const idMatch = rest.match(/#([A-Za-z0-9_-]+)/);
    const expectedId = idMatch ? idMatch[1] : null;
    if (idMatch) {
      rest = rest.replace(idMatch[0], '');
    }
    const parts = rest.split('.');
    const tag = parts[0];
    const classes = parts.slice(1).filter(Boolean);
    if (tag && this.tagName !== tag.toUpperCase()) return false;
    if (expectedId !== null && this.id !== expectedId) return false;
    const myClasses = String(this.className || '').split(/\s+/).filter(Boolean);
    if (!classes.every(c => myClasses.includes(String(c)))) return false;
    for (const { attr, val } of attrMatches) {
      const actual = this.getAttribute(attr);
      if (val === undefined ? actual === null : actual !== val) return false;
    }
    return true;
  }

  querySelector(selector) {
    for (const child of this.children) {
      if (!(child instanceof FakeElement)) continue;
      if (child.matchesSelector(selector)) return child;
      const nested = child.querySelector(selector);
      if (nested) return nested;
    }
    return null;
  }

  queryAll(pred) {
    const out = [];
    const walk = node => {
      if (!(node instanceof FakeElement)) return;
      if (pred(node)) out.push(node);
      for (const ch of node.children) walk(ch);
    };
    walk(this);
    return out;
  }

  findById(id) {
    return this.queryAll(n => n.id === id)[0] ?? null;
  }

  fullText() {
    let out = this.textContent || '';
    for (const ch of this.children) {
      if (ch instanceof FakeElement) out += ' ' + ch.fullText();
      else if (ch && typeof ch.textContent === 'string') out += ' ' + ch.textContent;
    }
    return out.trim();
  }

  allText() {
    const parts = [];
    const walk = node => {
      if (!node) return;
      if (node.textContent) parts.push(node.textContent);
      if (Array.isArray(node.children)) {
        for (const ch of node.children) walk(ch);
      }
    };
    walk(this);
    return parts.join(' ');
  }
}

/**
 * Wraps global {@code setTimeout} so timers >= 1s are unref'd and restores it on {@code testModule.after}.
 * @param {{ after: (fn: () => void) => void }} testModule
 */
export function installUnrefSetTimeout(testModule) {
  const rawSetTimeout = globalThis.setTimeout;
  globalThis.setTimeout = (fn, ms, ...args) => {
    const handle = rawSetTimeout(fn, ms, ...args);
    if (typeof ms === 'number' && ms >= 1000) handle.unref?.();
    return handle;
  };
  testModule.after(() => {
    globalThis.setTimeout = rawSetTimeout;
  });
}
