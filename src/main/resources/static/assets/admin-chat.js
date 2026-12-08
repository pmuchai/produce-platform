'use strict';

(() => {
  const widget = document.getElementById('admin-chat');
  if (!widget) return;
  const base = document.querySelector('meta[name="app-base"]').content;
  const csrf = document.querySelector('meta[name="csrf-token"]').content;
  const csrfHeader = document.querySelector('meta[name="csrf-header"]').content;
  const toggle = document.getElementById('admin-chat-toggle');
  const panel = document.getElementById('admin-chat-panel');
  const close = document.getElementById('admin-chat-close');
  const form = document.getElementById('admin-chat-form');
  const question = document.getElementById('admin-chat-question');
  const messages = document.getElementById('admin-chat-messages');
  const status = document.getElementById('admin-chat-status');
  const clear = document.getElementById('admin-chat-clear');
  let busy = false;
  const open = value => {
    panel.hidden = !value;
    toggle.setAttribute('aria-expanded', String(value));
    if (value) question.focus({preventScroll: true});
    else toggle.focus({preventScroll: true});
  };
  const append = (text, role, sources = []) => {
    const entry = document.createElement('p');
    entry.className = `admin-chat-message ${role}`;
    entry.textContent = text;
    if (sources.length) {
      const source = document.createElement('small');
      source.textContent = `Sources: ${sources.join(', ')}`;
      entry.append(source);
    }
    messages.append(entry);
    while (messages.children.length > 21) messages.firstElementChild.remove();
    messages.scrollTop = messages.scrollHeight;
  };
  const request = async (method, body) => {
    const response = await fetch(base + 'api/admin/chat', {
      method,
      headers: {Accept: 'application/json', 'Content-Type': 'application/json', [csrfHeader]: csrf},
      ...(body ? {body: JSON.stringify(body)} : {})
    });
    const sessionExpired = response.status === 401 || (response.status === 403
      && (await fetch(base + 'api/auth/me', {headers: {Accept: 'application/json'}})).status === 401);
    if (sessionExpired) {
      window.location.replace(base + 'login');
      return new Promise(() => {});
    }
    if (!response.ok) {
      let detail = `Chat request failed (${response.status}).`;
      if (response.headers.get('Content-Type')?.includes('json')) {
        const problem = await response.json();
        detail = problem.detail || detail;
      }
      throw new Error(detail);
    }
    return response.json();
  };
  const working = value => {
    busy = value;
    form.setAttribute('aria-busy', String(value));
    widget.querySelectorAll('button:not(#admin-chat-toggle):not(#admin-chat-close)').forEach(button => { button.disabled = value; });
    question.readOnly = value;
  };
  toggle.addEventListener('click', () => open(panel.hidden));
  close.addEventListener('click', () => open(false));
  panel.addEventListener('keydown', event => {
    if (event.key === 'Escape') { event.preventDefault(); open(false); }
  });
  widget.querySelectorAll('[data-chat-question]').forEach(button => {
    button.addEventListener('click', () => {
      question.value = button.dataset.chatQuestion;
      question.focus();
    });
  });
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (busy) return;
    const text = question.value.trim();
    if (!text) { question.focus(); return; }
    working(true);
    status.textContent = 'Checking read-only reports...';
    append(text, 'user');
    try {
      const result = await request('POST', {message: text});
      if (!result) return;
      append(result.answer, 'assistant', result.toolsUsed);
      question.value = '';
      status.textContent = '';
    } catch (error) {
      status.textContent = error instanceof TypeError ? 'Network error. Your question is retained; retry when connected.' : error.message;
    } finally {
      working(false);
      if (!panel.hidden) question.focus({preventScroll: true});
    }
  });
  clear.addEventListener('click', async () => {
    if (busy) return;
    working(true);
    try {
      if (!await request('DELETE')) return;
      messages.replaceChildren();
      append('Chat cleared. Ask about current stock or a profit summary.', 'assistant');
      question.value = '';
      status.textContent = '';
    } catch (error) {
      status.textContent = error instanceof TypeError ? 'Network error. Chat was not cleared.' : error.message;
    } finally {
      working(false);
    }
  });
})();
