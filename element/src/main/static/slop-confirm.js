'use strict';
// slop-confirm.js — the shared branded confirm modal. Every destructive
// action goes through window.slopConfirm(title, message, confirmLabel) and
// resolves true only on an explicit confirm.
// slop-confirm.js — destructive-action confirmations.
// slopSure: the slopbot confirmation standard (the 2026-12-08 designer
// ruling) — a TWO-CLICK pattern: the first click morphs the button to just
// "sure?", the SECOND click on the same button confirms the action, and if
// the user doesn't click again within the window (2s) the button reverts to
// normal on its own. No yes/no chips.
window.slopSure = (btn, timeoutMs = 2000) => {
  if (btn.dataset.asking === '1') return false;
  btn.dataset.asking = '1';
  btn._orig = btn.innerHTML;
  btn.innerHTML = '<span class="sure-ask">sure?</span>';
  btn.classList.add('sure-asking');
  btn._t = setTimeout(() => window.slopSureReset(btn), timeoutMs);
  return true;
};
window.slopSureReset = (btn) => {
  clearTimeout(btn._t);
  if (btn._orig !== undefined) btn.innerHTML = btn._orig;
  delete btn.dataset.asking;
  btn.classList.remove('sure-asking');
};

window.slopConfirm = (title, message, confirmLabel = 'Confirm') => new Promise((resolve) => {  const backdrop = document.createElement('div');
  backdrop.className = 'confirm-backdrop';
  backdrop.innerHTML = `
    <div class="confirm-card">
      <h4>${title}</h4><p>${message}</p>
      <div class="btns">
        <button class="btn ghost" data-x="no">Cancel</button>
        <button class="btn danger" data-x="yes">${confirmLabel}</button>
      </div>
    </div>`;
  const done = (yes) => { backdrop.remove(); resolve(yes); };
  backdrop.addEventListener('click', (e) => {
    if (e.target === backdrop) return done(false);
    const b = e.target.closest('[data-x]');
    if (b) done(b.dataset.x === 'yes');
  });
  document.body.appendChild(backdrop);
});
