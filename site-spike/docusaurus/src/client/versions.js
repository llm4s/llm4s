// #3780 spike: fills the navbar's version menu from /versions.json, so an old build offers newer versions too.
if (typeof window !== 'undefined') {
  const wire = () => {
    const sel = document.querySelector('.spike-version');
    if (!sel || sel.dataset.wired) return;
    sel.dataset.wired = '1';
    const current = sel.dataset.current;
    fetch('/versions.json').then((r) => r.json()).then((vs) => {
      sel.innerHTML = '';
      for (const v of vs) sel.add(new Option(v.title, v.url, false, v.version === current));
    }).catch(() => {});
    sel.addEventListener('change', () => {
      const rest = location.pathname.replace(/^\/[^/]+\//, '');
      if (sel.value) location.href = sel.value + rest;
    });
  };
  new MutationObserver(wire).observe(document.documentElement, { childList: true, subtree: true });
}
export function onRouteDidUpdate() {}
