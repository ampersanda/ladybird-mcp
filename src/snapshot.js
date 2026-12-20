// Runs inside the page. Returns [outline, elements], where `[ref=N]` in the outline is elements[N].
// The elements come back as BiDi node references, so nothing is left behind in the page.
export function snapshotPage(maxRefs) {
  const ROLES = {
    A: el => el.hasAttribute('href') && 'link',
    ARTICLE: 'article', ASIDE: 'complementary', BUTTON: 'button', DIALOG: 'dialog', FOOTER: 'contentinfo',
    FORM: 'form', H1: 'heading', H2: 'heading', H3: 'heading', H4: 'heading', H5: 'heading', H6: 'heading',
    HEADER: 'banner', IFRAME: 'iframe', IMG: 'img', LI: 'listitem', MAIN: 'main', NAV: 'navigation', OL: 'list',
    OPTION: 'option', PROGRESS: 'progressbar', SELECT: el => (el.multiple ? 'listbox' : 'combobox'),
    SUMMARY: 'button', TABLE: 'table', TD: 'cell', TEXTAREA: 'textbox', TH: 'columnheader', TR: 'row', UL: 'list',
    VIDEO: 'video', AUDIO: 'audio', CANVAS: 'canvas',
    INPUT: el =>
      ({ button: 'button', submit: 'button', reset: 'button', image: 'button', checkbox: 'checkbox', radio: 'radio',
        range: 'slider', number: 'spinbutton', search: 'searchbox', file: 'file input' })[el.type] ?? 'textbox',
  };
  const INTERACTIVE = new Set(['button', 'link', 'textbox', 'searchbox', 'checkbox', 'radio', 'combobox', 'listbox',
    'option', 'slider', 'spinbutton', 'switch', 'tab', 'menuitem', 'menuitemcheckbox', 'menuitemradio', 'treeitem',
    'file input', 'iframe', 'video', 'audio', 'canvas']);
  const NAMED_BY_CONTENT = new Set(['button', 'link', 'heading', 'option', 'tab', 'menuitem', 'menuitemcheckbox',
    'menuitemradio', 'treeitem', 'switch', 'checkbox', 'radio']);
  const SKIP = new Set(['SCRIPT', 'STYLE', 'NOSCRIPT', 'TEMPLATE', 'HEAD', 'LINK', 'META']);

  const lines = [];
  const elements = [];
  const clean = (text, max = 200) => {
    const flat = (text ?? '').replace(/\s+/g, ' ').trim();
    return flat.length > max ? `${flat.slice(0, max)}…` : flat;
  };
  const roleOf = el => {
    const explicit = el.getAttribute('role')?.trim().split(/\s+/)[0];
    if (explicit) return explicit === 'presentation' || explicit === 'none' ? '' : explicit;
    const role = ROLES[el.tagName];
    return (typeof role === 'function' ? role(el) : role) || (el.isContentEditable && !el.parentElement?.isContentEditable ? 'textbox' : '');
  };
  const nameOf = (el, role) => {
    const root = el.getRootNode();
    const labelledBy = (el.getAttribute('aria-labelledby') ?? '').split(/\s+/).filter(Boolean)
      .map(id => root.getElementById?.(id)?.textContent ?? '').join(' ');
    const isButtonInput = el.tagName === 'INPUT' && role === 'button';
    return clean(
      labelledBy.trim() || el.getAttribute('aria-label') ||
      [...(el.labels ?? [])].map(label => label.textContent).join(' ').trim() || el.getAttribute('alt') ||
      (isButtonInput && (el.value || el.type)) ||
      (NAMED_BY_CONTENT.has(role) && (el.innerText || el.querySelector('img[alt]')?.alt || el.querySelector('svg title')?.textContent)) ||
      el.getAttribute('title') || el.getAttribute('placeholder'),
    );
  };
  const stateOf = (el, role) => {
    const states = [];
    if (role === 'heading') states.push(`level=${el.getAttribute('aria-level') ?? el.tagName[1]}`);
    if (el.checked || el.getAttribute('aria-checked') === 'true') states.push('checked');
    if (el.disabled || el.getAttribute('aria-disabled') === 'true') states.push('disabled');
    if ((role === 'option' && el.selected) || el.getAttribute('aria-selected') === 'true') states.push('selected');
    const expanded = el.getAttribute('aria-expanded');
    if (expanded) states.push(expanded === 'true' ? 'expanded' : 'collapsed');
    if (el === el.getRootNode().activeElement && el !== document.body) states.push('focused');
    return states.map(state => ` [${state}]`).join('');
  };
  const valueOf = (el, role) => {
    if (el.type === 'password') return el.value ? '••••' : '';
    if (['textbox', 'searchbox', 'spinbutton', 'slider'].includes(role)) return clean(el.value ?? el.innerText);
    if (role === 'combobox' && el.tagName === 'SELECT') return clean(el.selectedOptions[0]?.text);
    return '';
  };

  const walk = (node, depth) => {
    if (node.nodeType === Node.TEXT_NODE) {
      const text = clean(node.data, 1000);
      if (text) lines.push(`${'  '.repeat(depth)}- text: ${text}`);
      return;
    }
    if (node.nodeType !== Node.ELEMENT_NODE || SKIP.has(node.tagName)) return;
    if (node.getAttribute('aria-hidden') === 'true') return;
    const style = getComputedStyle(node);
    if (style.display === 'none') return;
    const visible = style.visibility === 'visible'; // a hidden element can have visible children
    const role = visible ? roleOf(node) : '';
    const clickable = visible && style.cursor === 'pointer' && (!node.parentElement || getComputedStyle(node.parentElement).cursor !== 'pointer');
    let childDepth = depth;
    if (role || clickable || (visible && node.hasAttribute('onclick'))) {
      const label = role || 'clickable';
      const name = nameOf(node, label);
      let line = `${'  '.repeat(depth)}- ${label}${name ? ` ${JSON.stringify(name)}` : ''}${stateOf(node, label)}`;
      if ((INTERACTIVE.has(role) || !role || clickable || node.hasAttribute('tabindex')) && elements.length < maxRefs) {
        line += ` [ref=${elements.push(node) - 1}]`;
      }
      const value = valueOf(node, label);
      if (value) line += `: ${value}`;
      lines.push(line);
      childDepth++;
      if (['IFRAME', 'VIDEO', 'AUDIO', 'CANVAS', 'TEXTAREA', 'IMG'].includes(node.tagName)) return;
      // The name already says it all.
      if (NAMED_BY_CONTENT.has(role) && name && !name.endsWith('…') && !node.querySelector('a,button,input,select,textarea,[role],[onclick]') && clean(node.innerText) === name) return;
    }
    const children = node.shadowRoot ? node.shadowRoot.childNodes
      : node.tagName === 'SLOT' && node.assignedNodes().length ? node.assignedNodes() : node.childNodes;
    for (const child of children) if (visible || child.nodeType !== Node.TEXT_NODE) walk(child, childDepth);
  };
  walk(document.body ?? document.documentElement, 0);
  return [lines.join('\n'), elements];
}
