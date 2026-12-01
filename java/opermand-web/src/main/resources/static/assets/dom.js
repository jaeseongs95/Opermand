import { t } from './i18n.js';

export function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (value === null || value === undefined) continue;
    if (key === 'className') {
      node.className = value;
    } else if (key === 'textContent') {
      node.textContent = value;
    } else if (key.startsWith('on') && typeof value === 'function') {
      node.addEventListener(key.slice(2).toLowerCase(), value);
    } else {
      node.setAttribute(key, String(value));
    }
  }
  for (const child of children) {
    if (child !== null && child !== undefined) {
      node.append(child);
    }
  }
  return node;
}

export function alertBox(kind, text) {
  return el('div', { className: `alert ${kind}`, role: kind === 'error' ? 'alert' : 'status', textContent: text });
}

export function isComposingEvent(ev) {
  return Boolean(ev?.isComposing || ev?.keyCode === 229);
}

export async function runLocked(button, action) {
  if (!button || button.disabled) {
    return;
  }
  button.disabled = true;
  button.dataset.loading = 'true';
  try {
    return await action();
  } finally {
    delete button.dataset.loading;
    button.disabled = false;
  }
}

export function metricBox(label, value) {
  return el('div', { className: 'metric-box' },
    el('span', { textContent: label }),
    el('strong', { textContent: String(value ?? 0) })
  );
}

export function makeCopyButton(getText, extraClass = 'btn secondary small') {
  const btn = el('button', { type: 'button', className: extraClass, textContent: t('copyText') });
  let resetTimer = null;
  btn.addEventListener('click', async () => {
    const text = typeof getText === 'function' ? getText() : String(getText ?? '');
    if (!text) return;
    try {
      await globalThis.navigator?.clipboard?.writeText?.(text);
      btn.textContent = t('copiedText');
      if (resetTimer) globalThis.clearTimeout(resetTimer);
      resetTimer = globalThis.setTimeout(() => {
        btn.textContent = t('copyText');
      }, 1500);
    } catch {
      // Clipboard API unavailable in non-secure contexts; ignore silently.
    }
  });
  return btn;
}
