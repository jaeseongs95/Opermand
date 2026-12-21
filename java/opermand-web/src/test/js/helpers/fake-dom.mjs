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
    this.blurCalls = 0;
    this.selected = false;
    this.scrolled = 0;
    /** @type {any[]} */
    this.scrollCalls = [];
    /** @type {any} */
    this.classList = { toggle: () => {} };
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
    this.blurCalls += 1;
  }

  select() {
    this.selected = true;
  }

  scrollIntoView(opts) {
    this.scrolled += 1;
    this.scrollCalls.push(opts ?? {});
  }

  matchesSelector(selector) {
    const attrMatch = selector.match(/^([a-z0-9-]*)\[([^=\]]+)(?:="([^"]*)")?]$/i);
    if (attrMatch) {
      const [, tag, attr, val] = attrMatch;
      if (tag && this.tagName !== tag.toUpperCase()) return false;
      const actual = this.getAttribute(attr);
      return val === undefined ? actual !== null : actual === val;
    }
    const parts = selector.split('.');
    const tag = parts[0];
    const classes = parts.slice(1).filter(Boolean);
    if (tag && this.tagName !== tag.toUpperCase()) return false;
    const myClasses = String(this.className || '').split(/\s+/).filter(Boolean);
    return classes.every(c => myClasses.includes(String(c)));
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

  querySelectorAll(selector) {
    const out = [];
    for (const child of this.children) {
      if (!(child instanceof FakeElement)) continue;
      if (child.matchesSelector(selector)) out.push(child);
      out.push(...child.querySelectorAll(selector));
    }
    return out;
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
