'use strict';

const menu = document.querySelector('#menu');
const links = document.querySelector('#links');
const narrow = matchMedia('(max-width: 930px)');
function navigation(open) {
  menu.hidden = !narrow.matches;
  links.hidden = narrow.matches && !open;
  menu.setAttribute('aria-expanded', String(!links.hidden));
  menu.querySelector('span').textContent = links.hidden ? 'Menu' : 'Close';
  menu.setAttribute('aria-label', links.hidden ? 'Open navigation' : 'Close navigation');
}
navigation(false);
menu.addEventListener('click', () => navigation(links.hidden));
narrow.addEventListener('change', () => navigation(false));
document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && narrow.matches && !links.hidden) {
    navigation(false);
    menu.focus();
  }
});

const review = document.querySelector('#review');
if (review && 'ResizeObserver' in window) {
  // A disclosure, label wrap or resized draft can make a previously fitting panel too tall.
  const fit = () => review.classList.toggle('fits', review.offsetHeight + 40 <= window.innerHeight);
  new ResizeObserver(fit).observe(review);
  window.addEventListener('resize', fit);
}

const editor = document.querySelector('#editor');
if (editor) {
  const draft = document.querySelector('#draft');
  const copy = document.querySelector('#copy');
  const count = document.querySelector('#count');
  const confirmation = editor.querySelector('.confirm');
  const selection = editor.querySelector('#selection');
  const labels = editor.querySelector('#selected-labels');
  const comment = editor.querySelector('#selected-comment');
  const approve = confirmation.querySelector('button');
  const selected = () => Array.from(editor.querySelectorAll('[name=labels]:checked'), input => input.value);
  function summarize() {
    const chosen = selected();
    labels.textContent = chosen.length ? 'Add labels · ' + chosen.join(', ') : 'No labels to add';
    comment.textContent = draft.value.trim() ? 'Post a public comment' : 'No public comment';
    approve.disabled = chosen.length > 5 || (!chosen.length && !draft.value.trim());
  }
  confirmation.addEventListener('toggle', summarize);
  const state = () => new URLSearchParams(new FormData(editor)).toString();
  const initial = state();
  const update = () => {
    count.textContent = draft.value.length + ' / ' + draft.maxLength;
    count.classList.toggle('near-limit', draft.value.length >= draft.maxLength - 100);
    const n = selected().length;
    selection.textContent = n > 5 ? 'Remove ' + (n - 5) + ' to stay within five labels.' : n + ' of 5 selected';
    selection.classList.toggle('near-limit', n > 5);
    const save = editor.querySelector('.save button');
    if (save) save.disabled = n > 5;
    summarize();
    document.querySelector('#dirty').hidden = state() === initial;
    confirmation.open = false;
    copy.lastChild.textContent = 'Copy';
    copy.classList.remove('copied');
  };
  update();
  editor.addEventListener('input', update);
  copy.hidden = !navigator.clipboard;
  copy.setAttribute('aria-live', 'polite');
  copy.addEventListener('click', async () => {
    try {
      await navigator.clipboard.writeText(draft.value);
      copy.lastChild.textContent = 'Copied';
      copy.classList.add('copied');
    } catch {
      draft.select();
      copy.lastChild.textContent = 'Copy manually';
    }
  });
  function warn(event) {
    if (state() !== initial) {
      event.preventDefault();
      event.returnValue = true;
    }
  }
  window.addEventListener('beforeunload', warn);
  editor.addEventListener('submit', event => {
    if ((event.submitter?.hasAttribute('formaction') || editor.action.endsWith('/approve')) &&
        (!confirmation.open || approve.disabled || !window.confirm(
          'Approve these actions for GitHub?\n\n' + labels.textContent + '\n' + comment.textContent))) {
      event.preventDefault();
      return;
    }
    window.removeEventListener('beforeunload', warn);
  });
}
document.addEventListener('submit', event => {
  if (!event.defaultPrevented && event.submitter) {
    event.submitter.setAttribute('aria-busy', 'true');
    event.submitter.textContent = 'Submitting…';
  }
});
