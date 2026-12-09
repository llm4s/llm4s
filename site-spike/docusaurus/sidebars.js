// One sidebar per top-level tab, from the converter's spike-nav.json.
const nav = require('./spike-nav.json');
const TABS = ['Learn', 'Guides', 'Reference', 'Upgrade', 'Evaluate', 'Project'];
const id = (f) => f.replace(/\.md$/, '');
module.exports = Object.fromEntries(
  TABS.map((t) => [t.toLowerCase(), nav.filter((p) => p.tab === t).map((p) => ({ type: 'doc', id: id(p.file), label: p.label }))]),
);
