(function () {
  // Return the verified empty padding as a fraction of the visible viewport width.
  // Unknown structures, overlays and complex headers use native cutout protection.
  const w = window.visualViewport ? window.visualViewport.width : innerWidth;
  if (!w || (window.visualViewport && (visualViewport.offsetLeft || visualViewport.offsetTop))) return 0;
  function headerAt(x) {
    let el = document.elementFromPoint(x, 1);
    for (let depth = 0; el && depth < 12; depth++, el = el.parentElement) {
      const r = el.getBoundingClientRect(), s = getComputedStyle(el);
      if ((s.position === 'fixed' || s.position === 'sticky') && Math.abs(r.top) < 1 &&
          r.left <= 1 && r.right >= w - 1 && r.height <= Math.min(240, innerHeight / 2) &&
          parseFloat(s.paddingTop) > 0 && s.transform === 'none') return el;
    }
    return null;
  }
  const h = headerAt(w / 2);
  if (!h || h !== headerAt(w * .1) || h !== headerAt(w * .9)) return 0;
  const walk = document.createTreeWalker(h, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT);
  const range = document.createRange();
  let clearance = parseFloat(getComputedStyle(h).paddingTop), seen = false, count = 0;
  function consider(r) {
    if (r.width && r.height && r.right > 0 && r.left < w && r.bottom > 0) {
      seen = true; clearance = Math.min(clearance, Math.max(0, r.top));
    }
  }
  for (let n = h; n && clearance > 0; n = walk.nextNode()) {
    if (++count > 96) return 0;
    if (n.nodeType === 3) {
      if (n.length > 1024) return 0;
      if (n.textContent.trim()) { range.selectNodeContents(n); consider(range.getBoundingClientRect()); }
    } else {
      if (n.shadowRoot || n.matches('iframe,canvas,video')) return 0;
      for (const pseudo of ['::before','::after']) {
        const c = getComputedStyle(n,pseudo).content;
        if (c !== 'none' && c !== 'normal') return 0;
      }
      if (n !== h) consider(n.getBoundingClientRect());
    }
  }
  return seen ? Math.max(0, clearance) / w : 0;
})()
